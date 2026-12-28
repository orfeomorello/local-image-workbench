package com.localimage.workbench

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.PowerManager
import android.os.SharedMemory
import android.system.OsConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer

/**
 * Esecuzione isolata nel processo :inference.
 * - Nessun accesso alla rete: all'avvio installa un filtro seccomp che nega socket AF_INET/AF_INET6.
 * - Foreground Service con barra di avanzamento step-by-step e azione Annulla.
 * - IPC bidirezionale con la UI tramite Messenger + SharedMemory (fd ammessi solo nel
 *   messaggio Binder, non negli Intent di bind/startService; nessun limite da 1 MB).
 */
class InferenceService : Service() {
    companion object {
        const val ACTION_CANCEL = "com.localimage.workbench.CANCEL"
        const val ACTION_PANIC_WIPE = "com.localimage.workbench.PANIC_WIPE"
        const val EXTRA_PROMPT = "prompt"
        const val EXTRA_NEGATIVE = "negative"
        const val EXTRA_WIDTH = "width"
        const val EXTRA_HEIGHT = "height"
        const val EXTRA_STEPS = "steps"
        const val EXTRA_SEED = "seed"
        const val EXTRA_CFG = "cfg"
        const val EXTRA_VARIANT = "variant"
        const val EXTRA_DECODER = "decoder"
        const val EXTRA_FORCE_CPU = "force_cpu"
        const val EXTRA_REF_SHM = "ref_shm"
        const val EXTRA_MASK_SHM = "mask_shm"
        const val EXTRA_INPAINT_STRENGTH = "inpaint_strength"
        const val EXTRA_REPLY = "reply"
        const val EXTRA_SHM = "shm"
        const val EXTRA_BACKEND = "backend"
        const val EXTRA_START_MS = "start_ms"

        const val MSG_GENERATE = 4
        const val MSG_ATTACH = 5
        const val MSG_PROGRESS = 1
        const val MSG_DONE = 2
        const val MSG_ERROR = 3
        const val MSG_IDLE = 6
        const val MSG_ATTACHED = 7

        const val VARIANT_TURBO = "turbo"
        const val VARIANT_STANDARD = "standard"
        const val DECODER_VAE = "vae"
        const val DECODER_TAE = "tae"

        const val PROGRESS_STAGE = "stage"
        const val PROGRESS_DETAIL = "detail"
        const val PROGRESS_COMPLETED = "completed"
        const val PROGRESS_TOTAL = "total"
        const val STAGE_BACKEND = "backend"

        private const val CHANNEL = "qwen21_inference"
        private const val NOTIF_ID = 1
        private const val WAKE_LOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val PENDING_RESULT_TIMEOUT_MS = 10 * 60 * 1000L
        private const val PENDING_ERROR_TIMEOUT_MS = 2 * 60 * 1000L

        @JvmStatic
        external fun nativeInit(
            modelsDir: String,
            ditFile: String,
            textEncoderFile: String,
            visionEncoderFile: String,
            vaeFile: String,
            useTae: Boolean,
            backend: String,
            lowMem: Boolean,
            vaeTiling: Boolean,
            threads: Int,
            prefixCacheMode: String,
            maxVramGib: Float,
            maxRamGib: Float,
        ): Boolean

        @JvmStatic
        external fun nativeGenerate(
            prompt: String,
            negativePrompt: String,
            width: Int,
            height: Int,
            steps: Int,
            seed: Long,
            cfg: Float,
            refPixels: Array<ByteArray>,
            refDims: IntArray,
            maskPixels: ByteArray?,
            maskW: Int,
            maskH: Int,
            strength: Float,
        ): ByteArray?

        @JvmStatic
        external fun nativeCancel()

        @JvmStatic
        external fun nativePanicWipe()

        @JvmStatic
        external fun nativeConfigureAdspPath(nativeLibDir: String)

        @JvmStatic
        external fun nativeProbeHexagon(): String

        @JvmStatic
        external fun nativeProbeVulkan(minMemoryMb: Int): String

        @JvmStatic
        external fun nativeBlockNetwork(): Boolean

        @JvmStatic
        external fun nativeLastError(): String

        @Volatile
        private var progressSink: ((String, String, Long, Long) -> Unit)? = null

        @Volatile
        private var cachedHexagonProbe: String? = null

        @Volatile
        private var cachedVulkanProbe: String? = null

        @Volatile
        private var currentBackendBadge: String = ""

        /** Callback dal thread nativo (progressi di caricamento e campionamento). */
        @JvmStatic
        fun onNativeProgress(stage: String, detail: String, completed: Long, total: Long) {
            progressSink?.invoke(stage, detail, completed, total)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val stateLock = Any()
    private val incoming = Messenger(object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_GENERATE -> handleGenerate(msg.data)
                MSG_ATTACH -> handleAttach(msg.data)
            }
        }
    })
    private var activeJob: Job? = null

    @Volatile
    private var nativeLoaded: Boolean = false

    @Volatile
    private var nativeLoadError: String? = null

    @Volatile
    private var cancelRequested: Boolean = false

    @Volatile
    private var reply: Messenger? = null

    // Stato live + buffer risultato in RAM (solo se il processo UI muore mentre lo schermo e' bloccato).
    private var jobWidth: Int = 0
    private var jobHeight: Int = 0
    private var jobSeed: Long = -1L
    private var jobVariant: String = VARIANT_TURBO
    private var jobStartMs: Long = 0L
    private var lastStage: String = "probe"
    private var lastDetail: String = ""
    private var lastCompleted: Long = 0L
    private var lastTotal: Long = 0L
    private var lastBackendPayload: String = ""
    private var pendingResultShm: SharedMemory? = null
    private var pendingResultMeta: InferenceResultMeta? = null
    private var pendingError: String? = null

    private val pendingExpiryRunnable = Runnable {
        clearPendingState()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(NOTIF_ID)
        if (activeJob?.isActive != true) stopSelf()
    }

    private fun clearPendingState() {
        mainHandler.removeCallbacks(pendingExpiryRunnable)
        synchronized(stateLock) {
            runCatching { pendingResultShm?.close() }
            pendingResultShm = null
            pendingResultMeta = null
            pendingError = null
        }
    }

    private fun startFg(notif: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.notif_channel_name), NotificationManager.IMPORTANCE_LOW)
        )
        runCatching { startFg(notification(getString(R.string.notif_ready), 0, 0)) }
        try {
            System.loadLibrary("qwen21_sd")
            // FastRPC per eventuale Hexagon NPU (prima del seccomp; non usa socket IP).
            nativeConfigureAdspPath(applicationInfo.nativeLibraryDir)
            // Isolamento di rete: da qui in poi il processo :inference non puo' aprire socket IP.
            nativeBlockNetwork()
            nativeLoaded = true
        } catch (t: Throwable) {
            nativeLoaded = false
            nativeLoadError = "${t.javaClass.simpleName}: ${t.message ?: "native init failed"}"
        }
        progressSink = { stage, detail, completed, total -> publishProgress(stage, detail, completed, total) }
    }

    override fun onBind(intent: Intent?): IBinder = incoming.binder

    override fun onTimeout(startId: Int, fgsType: Int) {
        clearPendingState()
        if (nativeLoaded) {
            runCatching { nativeCancel() }
            runCatching { nativePanicWipe() }
        }
        activeJob?.cancel()
        stopSelf()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_CANCEL -> {
                cancelRequested = true
                clearPendingState()
                if (nativeLoaded) runCatching { nativeCancel() }
                if (activeJob?.isActive == true) {
                    publishProgress("cancel", "", 0, 0)
                } else {
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.cancel(NOTIF_ID)
                    stopSelf()
                }
            }
            ACTION_PANIC_WIPE -> {
                cancelRequested = true
                clearPendingState()
                if (nativeLoaded) {
                    runCatching { nativeCancel() }
                    runCatching { nativePanicWipe() }
                }
                activeJob?.cancel()
                synchronized(stateLock) { reply = null }
                val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.cancel(NOTIF_ID)
                stopSelf()
            }
            else -> {
                runCatching { startFg(notification(getString(R.string.notif_generating), 0, 0)) }
            }
        }
        return START_NOT_STICKY
    }

    /** Riaggancia una UI ricreata (dopo blocco schermo o kill del processo UI) al job o al risultato pronto. */
    private fun handleAttach(payload: Bundle) {
        val newReply: Messenger? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            payload.getParcelable(EXTRA_REPLY, Messenger::class.java)
        } else {
            @Suppress("DEPRECATION")
            payload.getParcelable(EXTRA_REPLY)
        }
        if (newReply == null) return

        var stopNow = false
        synchronized(stateLock) {
            val readyShm = pendingResultShm
            val readyMeta = pendingResultMeta
            val readyErr = pendingError
            when {
                readyShm != null -> {
                    val b = Bundle().apply {
                        putParcelable(EXTRA_SHM, readyShm)
                        if (readyMeta != null) {
                            putInt(EXTRA_WIDTH, readyMeta.width)
                            putInt(EXTRA_HEIGHT, readyMeta.height)
                            putLong(EXTRA_SEED, readyMeta.seed)
                            putString(EXTRA_VARIANT, readyMeta.variant)
                            putString(EXTRA_BACKEND, readyMeta.backend)
                        }
                    }
                    val delivered = runCatching { newReply.send(Message.obtain(null, MSG_DONE).apply { data = b }) }.isSuccess
                    if (delivered) {
                        mainHandler.removeCallbacks(pendingExpiryRunnable)
                        runCatching { readyShm.close() }
                        pendingResultShm = null
                        pendingResultMeta = null
                        stopNow = activeJob?.isActive != true
                    }
                }
                readyErr != null -> {
                    val delivered = runCatching { newReply.send(Message.obtain(null, MSG_ERROR, readyErr)) }.isSuccess
                    if (delivered) {
                        mainHandler.removeCallbacks(pendingExpiryRunnable)
                        pendingError = null
                        stopNow = activeJob?.isActive != true
                    }
                }
                activeJob?.isActive == true -> {
                    reply = newReply
                    val attachBundle = Bundle().apply {
                        putInt(EXTRA_WIDTH, jobWidth)
                        putInt(EXTRA_HEIGHT, jobHeight)
                        putLong(EXTRA_SEED, jobSeed)
                        putString(EXTRA_VARIANT, jobVariant)
                        putLong(EXTRA_START_MS, jobStartMs)
                    }
                    runCatching { newReply.send(Message.obtain(null, MSG_ATTACHED).apply { data = attachBundle }) }
                    if (lastBackendPayload.isNotBlank()) {
                        val bb = Bundle().apply {
                            putString(PROGRESS_STAGE, STAGE_BACKEND)
                            putString(PROGRESS_DETAIL, lastBackendPayload)
                            putLong(PROGRESS_COMPLETED, 0L)
                            putLong(PROGRESS_TOTAL, 0L)
                        }
                        runCatching { newReply.send(Message.obtain(null, MSG_PROGRESS).apply { data = bb }) }
                    }
                    val pb = Bundle().apply {
                        putString(PROGRESS_STAGE, lastStage)
                        putString(PROGRESS_DETAIL, lastDetail)
                        putLong(PROGRESS_COMPLETED, lastCompleted)
                        putLong(PROGRESS_TOTAL, lastTotal)
                    }
                    runCatching { newReply.send(Message.obtain(null, MSG_PROGRESS).apply { data = pb }) }
                }
                else -> {
                    runCatching { newReply.send(Message.obtain(null, MSG_IDLE)) }
                }
            }
        }
        if (stopNow) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIF_ID)
            stopSelf()
        }
    }

    /** Riceve il payload via Messenger: gli SharedMemory (fd) non possono viaggiare negli Intent. */
    private fun handleGenerate(payload: Bundle) {
        val messenger: Messenger? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            payload.getParcelable(EXTRA_REPLY, Messenger::class.java)
        } else {
            @Suppress("DEPRECATION")
            payload.getParcelable(EXTRA_REPLY)
        }
        if (activeJob?.isActive == true) {
            runCatching { messenger?.send(Message.obtain(null, MSG_ERROR, getString(R.string.status_busy))) }
            return
        }

        val prompt = payload.getString(EXTRA_PROMPT).orEmpty()
        val negative = payload.getString(EXTRA_NEGATIVE).orEmpty()
        val variant = payload.getString(EXTRA_VARIANT) ?: VARIANT_TURBO
        val decoder = payload.getString(EXTRA_DECODER) ?: DECODER_TAE
        val forceCpu = payload.getBoolean(EXTRA_FORCE_CPU, Settings(this).forceCpuFallback)
        val profile = HardwareProfiler.detect(this)
        val ramSnap = HardwareProfiler.currentRam(this)
        val (maxVramGib, maxRamGib) = HardwareProfiler.memoryBudgetsGib(ramSnap.availMb)
        val width = payload.getInt(EXTRA_WIDTH, profile.resolution)
        val height = payload.getInt(EXTRA_HEIGHT, width)
        val steps = payload.getInt(EXTRA_STEPS, if (variant == VARIANT_STANDARD) 20 else profile.steps)
        val seed = payload.getLong(EXTRA_SEED, -1L)
        val cfg = payload.getFloat(EXTRA_CFG, if (variant == VARIANT_STANDARD) 6.0f else 1.0f)
        val refShms: List<SharedMemory>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            payload.getParcelableArrayList(EXTRA_REF_SHM, SharedMemory::class.java)
        } else {
            @Suppress("DEPRECATION")
            payload.getParcelableArrayList(EXTRA_REF_SHM)
        }
        val maskShm: SharedMemory? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            payload.getParcelable(EXTRA_MASK_SHM, SharedMemory::class.java)
        } else {
            @Suppress("DEPRECATION")
            payload.getParcelable(EXTRA_MASK_SHM)
        }
        val inpaintStrength = payload.getFloat(EXTRA_INPAINT_STRENGTH, 0.9f)
        clearPendingState()
        synchronized(stateLock) {
            reply = messenger
            jobWidth = width
            jobHeight = height
            jobSeed = seed
            jobVariant = variant
            jobStartMs = System.currentTimeMillis()
            lastStage = "probe"
            lastDetail = ""
            lastCompleted = 0L
            lastTotal = 0L
            lastBackendPayload = ""
        }
        cancelRequested = false
        runCatching { startFg(notification(getString(R.string.notif_generating), 0, 0)) }

        if (!nativeLoaded) {
            sendError(getString(R.string.error_engine_native_load, nativeLoadError ?: "unknown"))
            refShms?.forEach { runCatching { it.close() } }
            maskShm?.let { runCatching { it.close() } }
            stopSelf()
            return
        }

        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermalStatus = pm.currentThermalStatus
        val threads = HardwareProfiler.threadsForThermal(profile, thermalStatus)
        if (thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            publishProgress("thermal", thermalStatus.toString(), 0, 0)
        }

        val wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LocalImageWorkbench:inference")
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
        val notif = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notif.notify(NOTIF_ID, notification(getString(R.string.notif_generating), 0, 0))

        activeJob = scope.launch {
            var refPixels: Array<ByteArray> = emptyArray()
            var refDims: IntArray = IntArray(0)
            var maskBytes: ByteArray? = null
            try {
                if (profile.tier == Tier.UNSUPPORTED) {
                    sendError(getString(R.string.profile_unsupported_error))
                    return@launch
                }

                // 0) Pre-flight: verifica che i file modello richiesti esistano davvero prima di chiamare C++.
                val modelsDirFile = getExternalFilesDir("models") ?: File(filesDir, "models")
                val modelsDir = modelsDirFile.absolutePath
                val ditFile = if (variant == VARIANT_STANDARD) profile.ditStandardFile else profile.ditFile
                val teCandidates = listOf(
                    profile.textEncoderFile,
                    HardwareProfiler.TEXT_ENCODER_Q3,
                    HardwareProfiler.TEXT_ENCODER_Q4,
                    HardwareProfiler.TEXT_ENCODER_W4A8,
                ).distinct().filter { it.isNotEmpty() }
                val teFile = teCandidates.firstOrNull { File(modelsDir, it).let { f -> f.isFile && f.length() > 0L } }
                    ?: profile.textEncoderFile

                val taePresent = File(modelsDir, profile.taeFile).let { it.isFile && it.length() > 0L }
                val fullVaePresent = File(modelsDir, HardwareProfiler.FULL_VAE).let { it.isFile && it.length() > 0L }
                val preferTae = decoder == DECODER_TAE || profile.vaeFile == profile.taeFile
                val (vaeFile, useTae) = when {
                    preferTae && taePresent -> profile.taeFile to true
                    preferTae && fullVaePresent -> HardwareProfiler.FULL_VAE to false
                    !preferTae && fullVaePresent -> HardwareProfiler.FULL_VAE to false
                    !preferTae && taePresent -> profile.taeFile to true
                    else -> profile.vaeFile to preferTae
                }

                val missingFiles = mutableListOf<String>()
                if (!File(modelsDir, ditFile).let { it.isFile && it.length() > 0L }) missingFiles += ditFile
                if (!File(modelsDir, teFile).let { it.isFile && it.length() > 0L }) missingFiles += teFile
                if (!File(modelsDir, vaeFile).let { it.isFile && it.length() > 0L }) missingFiles += vaeFile
                if (missingFiles.isNotEmpty()) {
                    sendError(getString(R.string.error_missing_models_list, missingFiles.joinToString(", ")))
                    return@launch
                }

                val hasRefs = !refShms.isNullOrEmpty()
                val isGgufTe = teFile.endsWith(".gguf", ignoreCase = true)
                val visionFile = if (hasRefs && isGgufTe) {
                    if (!File(modelsDir, profile.visionEncoderFile).let { it.isFile && it.length() > 0L }) {
                        sendError(getString(R.string.error_missing_vision_mmproj))
                        return@launch
                    }
                    profile.visionEncoderFile
                } else {
                    ""
                }

                // 1) Catena acceleratori: NPU Hexagon HTP0 -> GPU Vulkan -> CPU (oppure CPU safe mode).
                val (candidates, baseNotes) = if (forceCpu) {
                    BackendChain.plan("", "", threads, forceCpu = true)
                } else {
                    val hexProbe = cachedHexagonProbe ?: nativeProbeHexagon().also { cachedHexagonProbe = it }
                    val vkProbe = cachedVulkanProbe ?: run {
                        val minMb = if (profile.lowMem) 1024 else 2048
                        nativeProbeVulkan(minMb).also { cachedVulkanProbe = it }
                    }
                    BackendChain.plan(hexProbe, vkProbe, threads, forceCpu = false)
                }
                val notes = baseNotes.toMutableList()

                // 2) Inizializza il contesto provando i backend in ordine (pipeline sequenziale run_once=true).
                var activeCandidate: BackendCandidate? = null
                var lastNativeErr = ""
                for (candidate in candidates) {
                    publishProgress("probe", candidate.badge, 0, 0)
                    val ok = nativeInit(
                        modelsDir, ditFile, teFile, visionFile, vaeFile, useTae,
                        candidate.id, profile.lowMem, profile.vaeTiling, threads, profile.prefixCacheMode,
                        maxVramGib, maxRamGib,
                    )
                    if (ok) {
                        activeCandidate = candidate
                        break
                    }
                    val detailErr = runCatching { nativeLastError() }.getOrDefault("")
                    if (detailErr.isNotBlank()) lastNativeErr = detailErr
                    notes += "${candidate.badge}: init failed"
                    if (candidate.id == "hexagon") cachedHexagonProbe = "hexagon_fallback|init failed"
                    if (candidate.id == "vulkan") cachedVulkanProbe = "vulkan_fallback|init failed"
                }
                if (activeCandidate == null) {
                    val base = getString(R.string.error_load_weights)
                    sendError(if (lastNativeErr.isNotBlank()) "$base ($lastNativeErr)" else base)
                    return@launch
                }
                currentBackendBadge = activeCandidate.badge
                val fullDetail = if (notes.isEmpty()) {
                    activeCandidate.detail
                } else {
                    "${activeCandidate.detail} (${notes.joinToString("; ")})"
                }
                publishProgress(STAGE_BACKEND, "${activeCandidate.badge}|$fullDetail", 0, 0)

                // 3) Immagini di riferimento + eventuale maschera inpainting: solo SharedMemory in RAM.
                val refs = readRefs(refShms)
                refPixels = refs.first
                refDims = refs.second
                val maskPair = readMask(maskShm)
                maskBytes = maskPair.first
                val maskW = maskPair.second
                val maskH = maskPair.third

                val rgba = nativeGenerate(
                    prompt, negative, width, height, steps, seed, cfg,
                    refPixels, refDims, maskBytes, maskW, maskH, inpaintStrength,
                )
                if (rgba == null) {
                    val err = runCatching { nativeLastError() }.getOrDefault("")
                    if (cancelRequested || err.isBlank()) {
                        sendError(getString(R.string.status_cancelled))
                    } else {
                        sendError("${getString(R.string.error_generic)}: $err")
                    }
                } else {
                    val shm = SharedMemory.create("qwen21_out", rgba.size)
                    val buf = shm.mapReadWrite()
                    try {
                        buf.put(rgba)
                    } finally {
                        SharedMemory.unmap(buf)
                    }
                    shm.setProtect(OsConstants.PROT_READ)
                    rgba.fill(0)
                    val meta = InferenceResultMeta(
                        width = width,
                        height = height,
                        seed = seed,
                        variant = variant,
                        backend = currentBackendBadge,
                        prompt = "",
                    )
                    val b = Bundle().apply {
                        putParcelable(EXTRA_SHM, shm)
                        putInt(EXTRA_WIDTH, meta.width)
                        putInt(EXTRA_HEIGHT, meta.height)
                        putLong(EXTRA_SEED, meta.seed)
                        putString(EXTRA_VARIANT, meta.variant)
                        putString(EXTRA_BACKEND, meta.backend)
                    }
                    val delivered = synchronized(stateLock) {
                        val ok = reply != null && runCatching {
                            reply?.send(Message.obtain(null, MSG_DONE).apply { data = b })
                        }.isSuccess
                        if (!ok) {
                            // UI assente/terminata durante il blocco schermo: conserva in RAM fino al ritorno.
                            pendingResultShm = shm
                            pendingResultMeta = meta
                        }
                        ok
                    }
                    if (delivered) {
                        runCatching { shm.close() }
                    } else {
                        notif.notify(NOTIF_ID, notification(getString(R.string.notif_result_ready), 0, 0, ready = true))
                        mainHandler.removeCallbacks(pendingExpiryRunnable)
                        mainHandler.postDelayed(pendingExpiryRunnable, PENDING_RESULT_TIMEOUT_MS)
                    }
                }
            } catch (t: Throwable) {
                sendError(t.message ?: "${t.javaClass.simpleName}: ${getString(R.string.error_generic)}")
            } finally {
                for (px in refPixels) px.fill(0)
                refPixels = emptyArray()
                refDims.fill(0)
                maskBytes?.fill(0)
                maskBytes = null
                refShms?.forEach { runCatching { it.close() } }
                maskShm?.let { runCatching { it.close() } }
                if (wakeLock.isHeld) wakeLock.release()
                if (nativeLoaded) runCatching { nativePanicWipe() }
                val keepAliveForPending = synchronized(stateLock) {
                    reply = null
                    pendingResultShm != null || pendingError != null
                }
                if (!keepAliveForPending) {
                    notif.cancel(NOTIF_ID)
                    stopSelf()
                }
            }
        }
    }

    /** Legge le immagini di riferimento da SharedMemory ([w:BE32,h:BE32] + RGBA) e azzera i buffer. */
    private fun readRefs(shms: List<SharedMemory>?): Pair<Array<ByteArray>, IntArray> {
        val pixels = ArrayList<ByteArray>()
        val dims = ArrayList<Int>()
        shms?.forEach { shm ->
            try {
                val size = shm.size
                if (size in 9..(64L * 1024 * 1024)) {
                    val buf = shm.mapReadOnly()
                    try {
                        val bytes = ByteArray(size.toInt())
                        buf.get(bytes)
                        val bb = ByteBuffer.wrap(bytes)
                        val w = bb.getInt(0)
                        val h = bb.getInt(4)
                        if (w in 1..4096 && h in 1..4096 && 8L + w.toLong() * h.toLong() * 4L == size.toLong()) {
                            val px = bytes.copyOfRange(8, bytes.size)
                            bytes.fill(0)
                            pixels += px
                            dims += w
                            dims += h
                        } else {
                            bytes.fill(0)
                        }
                    } finally {
                        SharedMemory.unmap(buf)
                    }
                }
            } catch (_: Exception) {
                // riferimento non valido: ignorato
            } finally {
                runCatching { shm.close() }
            }
        }
        return pixels.toTypedArray() to dims.toIntArray()
    }

    /** Legge la maschera 1-canale da SharedMemory ([w:BE32,h:BE32] + bytes). */
    private fun readMask(shm: SharedMemory?): Triple<ByteArray?, Int, Int> {
        if (shm == null) return Triple(null, 0, 0)
        return try {
            val size = shm.size
            if (size in 9..(32L * 1024 * 1024)) {
                val buf = shm.mapReadOnly()
                try {
                    val bytes = ByteArray(size.toInt())
                    buf.get(bytes)
                    val bb = ByteBuffer.wrap(bytes)
                    val w = bb.getInt(0)
                    val h = bb.getInt(4)
                    if (w in 1..4096 && h in 1..4096 && 8L + w.toLong() * h.toLong() == size.toLong()) {
                        val mask = bytes.copyOfRange(8, bytes.size)
                        bytes.fill(0)
                        Triple(mask, w, h)
                    } else {
                        bytes.fill(0)
                        Triple(null, 0, 0)
                    }
                } finally {
                    SharedMemory.unmap(buf)
                }
            } else {
                Triple(null, 0, 0)
            }
        } catch (_: Exception) {
            Triple(null, 0, 0)
        } finally {
            runCatching { shm.close() }
        }
    }

    private fun publishProgress(stage: String, detail: String, completed: Long, total: Long) {
        synchronized(stateLock) {
            if (stage == STAGE_BACKEND) {
                lastBackendPayload = detail
            } else {
                lastStage = stage
                lastDetail = detail
                lastCompleted = completed
                lastTotal = total
            }
        }
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val prefix = if (currentBackendBadge.isNotEmpty()) "[$currentBackendBadge] " else ""
        val text = when (stage) {
            STAGE_BACKEND -> getString(R.string.notif_backend, detail.substringAfter('|', detail))
            "sampling" -> prefix + getString(R.string.stage_sampling) + " " + getString(R.string.notif_progress, completed, total)
            "loading" -> prefix + getString(R.string.stage_loading) + " " + getString(R.string.notif_progress, completed, total)
            "probe" -> getString(R.string.notif_backend, detail)
            "thermal" -> getString(R.string.thermal_severe)
            "cancel" -> getString(R.string.notif_cancelling)
            else -> prefix + getString(R.string.stage_other)
        }
        nm.notify(NOTIF_ID, notification(text, completed.toInt(), total.toInt()))
        val b = Bundle().apply {
            putString(PROGRESS_STAGE, stage)
            putString(PROGRESS_DETAIL, detail)
            putLong(PROGRESS_COMPLETED, completed)
            putLong(PROGRESS_TOTAL, total)
        }
        val target = synchronized(stateLock) { reply }
        runCatching { target?.send(Message.obtain(null, MSG_PROGRESS).apply { data = b }) }
    }

    private fun sendError(message: String) {
        val delivered = synchronized(stateLock) {
            val ok = reply != null && runCatching { reply?.send(Message.obtain(null, MSG_ERROR, message)) }.isSuccess
            if (!ok && !cancelRequested) {
                pendingError = message
            }
            ok
        }
        if (!delivered && !cancelRequested) {
            mainHandler.removeCallbacks(pendingExpiryRunnable)
            mainHandler.postDelayed(pendingExpiryRunnable, PENDING_ERROR_TIMEOUT_MS)
        }
    }

    private fun notification(text: String, completed: Int, total: Int, ready: Boolean = false): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val actionIntent = PendingIntent.getService(
            this, 0,
            Intent(this, InferenceService::class.java).setAction(if (ready) ACTION_PANIC_WIPE else ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val actionBtn = Notification.Action.Builder(
            android.R.drawable.ic_menu_close_clear_cancel,
            getString(if (ready) R.string.clear_ram_button else R.string.action_cancel),
            actionIntent,
        ).build()
        val builder = Notification.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.notif_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_gallery)
            .setContentIntent(openIntent)
            .setOngoing(!ready)
            .addAction(actionBtn)
        if (!ready && total > 0) {
            builder.setProgress(total, completed.coerceIn(0, total), false)
            builder.setSubText(getString(R.string.notif_progress, completed, total))
        }
        return builder.build()
    }

    override fun onDestroy() {
        clearPendingState()
        progressSink = null
        scope.cancel()
        super.onDestroy()
    }
}

/** Decodifica il buffer SharedMemory: [w:Int32 big-endian, h:Int32 big-endian] + pixel RGBA interleaved. */
fun decodeSharedMemory(shm: SharedMemory): Bitmap? {
    val size = shm.size
    if (size < 8) {
        shm.close()
        return null
    }
    val buf: ByteBuffer = shm.mapReadOnly()
    val bytes = ByteArray(size.toInt())
    return try {
        buf.get(bytes)
        decodeRgba(bytes)
    } finally {
        bytes.fill(0)
        SharedMemory.unmap(buf)
        shm.close()
    }
}

/** Decodifica il buffer raw [w:Int32 big-endian, h:Int32 big-endian] + pixel RGBA interleaved. */
fun decodeRgba(bytes: ByteArray): Bitmap? {
    if (bytes.size < 8) return null
    val w = ByteBuffer.wrap(bytes, 0, 4).int
    val h = ByteBuffer.wrap(bytes, 4, 4).int
    val needed = 8L + w.toLong() * h.toLong() * 4L
    if (w <= 0 || h <= 0 || bytes.size.toLong() < needed) return null
    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val px = IntArray(w * h)
    for (i in 0 until w * h) {
        val r = bytes[8 + 4 * i].toInt() and 0xff
        val g = bytes[8 + 4 * i + 1].toInt() and 0xff
        val b = bytes[8 + 4 * i + 2].toInt() and 0xff
        val a = bytes[8 + 4 * i + 3].toInt() and 0xff
        px[i] = (a shl 24) or (r shl 16) or (g shl 8) or b
    }
    bmp.setPixels(px, 0, w, 0, 0, w, h)
    return bmp
}
