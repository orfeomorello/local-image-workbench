package com.localimage.workbench

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SharedMemory

/** Richiesta di inferenza verso il processo isolato :inference. */
data class InferenceRequest(
    val prompt: String,
    val negativePrompt: String = "",
    val width: Int,
    val height: Int = width,
    val steps: Int,
    val seed: Long = -1L,
    val cfg: Float = 1.0f,
    val variant: String = InferenceService.VARIANT_TURBO,
    val decoder: String = InferenceService.DECODER_TAE,
    val refs: List<RefImage> = emptyList(),
    val maskPixels: ByteArray? = null,
    val maskWidth: Int = 0,
    val maskHeight: Int = 0,
    val inpaintStrength: Float = 0.9f,
    val forceCpu: Boolean = false,
)

data class InferenceProgress(
    val stage: String,
    val detail: String,
    val completed: Long,
    val total: Long,
)

/**
 * Client della UI per InferenceService (IPC con Messenger + SharedMemory + watchdog anti-blocco).
 *
 * Usa sempre `applicationContext` per il binding del servizio (sopravvive alla ricreazione di
 * MainActivity su blocco schermo/rotazione) e supporta [attachIfRunning] per riagganciarsi
 * automaticamente a una generazione in corso o recuperare un risultato pronto in RAM dopo che
 * Android ha terminato il processo UI in background.
 */
object InferenceClient {
    private const val STARTUP_WATCHDOG_MS = 15_000L
    private const val ATTACH_PROBE_TIMEOUT_MS = 1_500L

    @Volatile
    private var activeSession: ActiveBinding? = null

    private class ActiveBinding(
        val appContext: Context,
        val conn: ServiceConnection,
    )

    val isBound: Boolean get() = activeSession != null

    /**
     * Avvia la generazione. Le immagini di riferimento vengono passate in RAM tramite
     * SharedMemory (nessun limite Binder da 1 MB, nessun file su disco).
     * [onLmkd] viene chiamato se il processo :inference muore (OOM/lmkd) dopo la connessione.
     */
    fun run(
        context: Context,
        request: InferenceRequest,
        onProgress: (InferenceProgress) -> Unit,
        onDone: (Bitmap?, InferenceResultMeta) -> Unit,
        onError: (String) -> Unit,
        onLmkd: () -> Unit,
    ) {
        val appCtx = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        var finished = false
        var connected = false
        var boundBinder: IBinder? = null
        lateinit var conn: ServiceConnection
        var bindingRef: ActiveBinding? = null
        val refShms = ArrayList<SharedMemory>()
        var maskShm: SharedMemory? = null

        lateinit var deathRecipient: IBinder.DeathRecipient
        lateinit var startupWatchdog: Runnable

        fun closeRefs() {
            refShms.forEach { runCatching { it.close() } }
            refShms.clear()
            maskShm?.let { runCatching { it.close() } }
            maskShm = null
        }

        fun finish(action: () -> Unit) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(startupWatchdog)
            boundBinder?.let { b ->
                runCatching { b.unlinkToDeath(deathRecipient, 0) }
            }
            boundBinder = null
            if (activeSession === bindingRef) activeSession = null
            try {
                appCtx.unbindService(conn)
            } catch (_: IllegalArgumentException) {
            }
            closeRefs()
            action()
        }

        startupWatchdog = Runnable {
            if (!finished && !connected) {
                finish { onError(appCtx.getString(R.string.error_engine_start_failed)) }
            }
        }

        deathRecipient = IBinder.DeathRecipient {
            mainHandler.post {
                if (!finished) {
                    finish { onLmkd() }
                }
            }
        }

        val reply = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (finished) return
                mainHandler.removeCallbacks(startupWatchdog)
                when (msg.what) {
                    InferenceService.MSG_PROGRESS -> {
                        connected = true
                        val data = msg.data
                        onProgress(
                            InferenceProgress(
                                stage = data.getString(InferenceService.PROGRESS_STAGE).orEmpty(),
                                detail = data.getString(InferenceService.PROGRESS_DETAIL).orEmpty(),
                                completed = data.getLong(InferenceService.PROGRESS_COMPLETED, 0L),
                                total = data.getLong(InferenceService.PROGRESS_TOTAL, 0L),
                            )
                        )
                    }
                    InferenceService.MSG_DONE -> {
                        val (bmp, meta) = decodeDoneMessage(msg.data, request)
                        finish { onDone(bmp, meta) }
                    }
                    InferenceService.MSG_ERROR -> {
                        finish { onError(msg.obj as? String ?: appCtx.getString(R.string.error_generic)) }
                    }
                }
            }
        })

        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (finished) return
                connected = true
                mainHandler.removeCallbacks(startupWatchdog)
                boundBinder = service
                runCatching { service?.linkToDeath(deathRecipient, 0) }
                val remote = service?.let { Messenger(it) }
                if (remote == null) {
                    finish { onError(appCtx.getString(R.string.error_engine_start_failed)) }
                    return
                }
                val data = Bundle().apply {
                    putString(InferenceService.EXTRA_PROMPT, request.prompt)
                    putString(InferenceService.EXTRA_NEGATIVE, request.negativePrompt)
                    putInt(InferenceService.EXTRA_WIDTH, request.width)
                    putInt(InferenceService.EXTRA_HEIGHT, request.height)
                    putInt(InferenceService.EXTRA_STEPS, request.steps)
                    putLong(InferenceService.EXTRA_SEED, request.seed)
                    putFloat(InferenceService.EXTRA_CFG, request.cfg)
                    putString(InferenceService.EXTRA_VARIANT, request.variant)
                    putString(InferenceService.EXTRA_DECODER, request.decoder)
                    putBoolean(InferenceService.EXTRA_FORCE_CPU, request.forceCpu)
                    if (refShms.isNotEmpty()) putParcelableArrayList(InferenceService.EXTRA_REF_SHM, refShms)
                    maskShm?.let {
                        putParcelable(InferenceService.EXTRA_MASK_SHM, it)
                        putFloat(InferenceService.EXTRA_INPAINT_STRENGTH, request.inpaintStrength)
                    }
                    putParcelable(InferenceService.EXTRA_REPLY, reply)
                }
                val msg = Message.obtain(null, InferenceService.MSG_GENERATE).apply { this.data = data }
                val sent = runCatching { remote.send(msg) }
                if (sent.isFailure) {
                    msg.recycle()
                    finish { onError(sent.exceptionOrNull()?.message ?: appCtx.getString(R.string.error_engine_start_failed)) }
                    return
                }
                closeRefs()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                finish {
                    if (connected) onLmkd() else onError(appCtx.getString(R.string.error_engine_start_failed))
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                finish {
                    if (connected) onLmkd() else onError(appCtx.getString(R.string.error_engine_start_failed))
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                finish { onError(appCtx.getString(R.string.error_engine_start_failed)) }
            }
        }

        // Prepara i riferimenti in SharedMemory: [w:BE32, h:BE32] + RGBA.
        val refs = request.refs.take(RefImageLoader.MAX_REFS)
        try {
            for (ref in refs) {
                val pixels = ref.toRgba()
                try {
                    val shm = SharedMemory.create("qwen21_ref", 8 + pixels.size)
                    val buf = shm.mapReadWrite()
                    try {
                        buf.putInt(ref.width)
                        buf.putInt(ref.height)
                        buf.put(pixels)
                    } finally {
                        SharedMemory.unmap(buf)
                    }
                    refShms.add(shm)
                } finally {
                    pixels.fill(0)
                }
            }
        } catch (_: Exception) {
            refShms.forEach { runCatching { it.close() } }
            refShms.clear()
        }

        val mask = request.maskPixels
        if (mask != null && request.maskWidth > 0 && request.maskHeight > 0 &&
            mask.size == request.maskWidth * request.maskHeight
        ) {
            try {
                val shm = SharedMemory.create("qwen21_mask", 8 + mask.size)
                val buf = shm.mapReadWrite()
                try {
                    buf.putInt(request.maskWidth)
                    buf.putInt(request.maskHeight)
                    buf.put(mask)
                } finally {
                    SharedMemory.unmap(buf)
                }
                maskShm = shm
            } catch (_: Exception) {
                maskShm = null
            } finally {
                mask.fill(0)
            }
        }

        val i = Intent(appCtx, InferenceService::class.java)
        bindingRef = ActiveBinding(appCtx, conn)
        activeSession = bindingRef

        try {
            mainHandler.postDelayed(startupWatchdog, STARTUP_WATCHDOG_MS)
            val bound = appCtx.bindService(i, conn, Context.BIND_AUTO_CREATE)
            if (!bound) {
                finish { onError(appCtx.getString(R.string.error_engine_start_failed)) }
                return
            }
            appCtx.startForegroundService(i)
        } catch (e: Exception) {
            finish { onError(e.message ?: appCtx.getString(R.string.error_engine_start_failed)) }
        }
    }

    /**
     * Tenta di riagganciarsi a un `InferenceService` gia' attivo (flags = 0: non avvia il processo
     * se e' spento) per riprendere la barra di avanzamento o ritirare un'immagine completata
     * mentre lo schermo era bloccato / il processo UI era stato chiuso dal sistema.
     */
    fun attachIfRunning(
        context: Context,
        onAttached: (width: Int, height: Int, seed: Long, variant: String, startMs: Long) -> Unit,
        onProgress: (InferenceProgress) -> Unit,
        onDone: (Bitmap?, InferenceResultMeta) -> Unit,
        onError: (String) -> Unit,
        onLmkd: () -> Unit,
    ) {
        if (activeSession != null) return
        val appCtx = context.applicationContext
        val mainHandler = Handler(Looper.getMainLooper())
        var finished = false
        var attachedToJob = false
        var boundBinder: IBinder? = null
        lateinit var conn: ServiceConnection
        var bindingRef: ActiveBinding? = null

        lateinit var deathRecipient: IBinder.DeathRecipient
        lateinit var probeTimeout: Runnable

        fun finish(action: () -> Unit) {
            if (finished) return
            finished = true
            mainHandler.removeCallbacks(probeTimeout)
            boundBinder?.let { b ->
                runCatching { b.unlinkToDeath(deathRecipient, 0) }
            }
            boundBinder = null
            if (activeSession === bindingRef) activeSession = null
            try {
                appCtx.unbindService(conn)
            } catch (_: IllegalArgumentException) {
            }
            action()
        }

        probeTimeout = Runnable {
            if (!finished && !attachedToJob) {
                finish {}
            }
        }

        deathRecipient = IBinder.DeathRecipient {
            mainHandler.post {
                if (!finished && attachedToJob) {
                    finish { onLmkd() }
                } else {
                    finish {}
                }
            }
        }

        val reply = Messenger(object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (finished) return
                mainHandler.removeCallbacks(probeTimeout)
                when (msg.what) {
                    InferenceService.MSG_ATTACHED -> {
                        attachedToJob = true
                        val d = msg.data
                        onAttached(
                            d.getInt(InferenceService.EXTRA_WIDTH, 0),
                            d.getInt(InferenceService.EXTRA_HEIGHT, 0),
                            d.getLong(InferenceService.EXTRA_SEED, -1L),
                            d.getString(InferenceService.EXTRA_VARIANT) ?: InferenceService.VARIANT_TURBO,
                            d.getLong(InferenceService.EXTRA_START_MS, System.currentTimeMillis()),
                        )
                    }
                    InferenceService.MSG_PROGRESS -> {
                        attachedToJob = true
                        val data = msg.data
                        onProgress(
                            InferenceProgress(
                                stage = data.getString(InferenceService.PROGRESS_STAGE).orEmpty(),
                                detail = data.getString(InferenceService.PROGRESS_DETAIL).orEmpty(),
                                completed = data.getLong(InferenceService.PROGRESS_COMPLETED, 0L),
                                total = data.getLong(InferenceService.PROGRESS_TOTAL, 0L),
                            )
                        )
                    }
                    InferenceService.MSG_DONE -> {
                        val (bmp, meta) = decodeDoneMessage(msg.data, null)
                        finish { onDone(bmp, meta) }
                    }
                    InferenceService.MSG_ERROR -> {
                        finish { onError(msg.obj as? String ?: appCtx.getString(R.string.error_generic)) }
                    }
                    InferenceService.MSG_IDLE -> {
                        finish {}
                    }
                }
            }
        })

        conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (finished) return
                boundBinder = service
                runCatching { service?.linkToDeath(deathRecipient, 0) }
                val remote = service?.let { Messenger(it) }
                if (remote == null) {
                    finish {}
                    return
                }
                val data = Bundle().apply { putParcelable(InferenceService.EXTRA_REPLY, reply) }
                val msg = Message.obtain(null, InferenceService.MSG_ATTACH).apply { this.data = data }
                if (runCatching { remote.send(msg) }.isFailure) {
                    msg.recycle()
                    finish {}
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                finish { if (attachedToJob) onLmkd() }
            }

            override fun onBindingDied(name: ComponentName?) {
                finish { if (attachedToJob) onLmkd() }
            }

            override fun onNullBinding(name: ComponentName?) {
                finish {}
            }
        }

        val i = Intent(appCtx, InferenceService::class.java)
        bindingRef = ActiveBinding(appCtx, conn)
        activeSession = bindingRef
        try {
            mainHandler.postDelayed(probeTimeout, ATTACH_PROBE_TIMEOUT_MS)
            // flags = 0: si aggancia SOLO se il servizio :inference e' gia' in esecuzione.
            val ok = appCtx.bindService(i, conn, 0)
            if (!ok) finish {}
        } catch (_: Exception) {
            finish {}
        }
    }

    private fun decodeDoneMessage(data: Bundle, request: InferenceRequest?): Pair<Bitmap?, InferenceResultMeta> {
        val shm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            data.getParcelable(InferenceService.EXTRA_SHM, SharedMemory::class.java)
        } else {
            @Suppress("DEPRECATION")
            data.getParcelable(InferenceService.EXTRA_SHM)
        }
        val bmp = shm?.let { decodeSharedMemory(it) }
        val meta = InferenceResultMeta(
            width = data.getInt(InferenceService.EXTRA_WIDTH, request?.width ?: bmp?.width ?: 0),
            height = data.getInt(InferenceService.EXTRA_HEIGHT, request?.height ?: bmp?.height ?: 0),
            seed = data.getLong(InferenceService.EXTRA_SEED, request?.seed ?: -1L),
            variant = data.getString(InferenceService.EXTRA_VARIANT) ?: request?.variant ?: InferenceService.VARIANT_TURBO,
            backend = data.getString(InferenceService.EXTRA_BACKEND).orEmpty(),
            prompt = "",
        )
        return bmp to meta
    }

    private fun isInferenceProcessRunning(context: Context): Boolean {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        val target = "${context.packageName}:inference"
        return runCatching { am.runningAppProcesses?.any { it.processName == target } == true }.getOrDefault(false)
    }

    /** Invia Panic Wipe al processo :inference (annulla e libera il contesto nativo). */
    fun panicWipe(context: Context) {
        val appCtx = context.applicationContext
        val hadSession = activeSession != null
        activeSession?.let { active ->
            activeSession = null
            runCatching { appCtx.unbindService(active.conn) }
        }
        if (hadSession || isInferenceProcessRunning(appCtx)) {
            runCatching {
                appCtx.startService(
                    Intent(appCtx, InferenceService::class.java).setAction(InferenceService.ACTION_PANIC_WIPE)
                )
            }
        }
    }

    /** Annulla la generazione in corso (cancellazione cooperativa lato core). */
    fun cancel(context: Context) {
        val appCtx = context.applicationContext
        runCatching {
            appCtx.startService(
                Intent(appCtx, InferenceService::class.java).setAction(InferenceService.ACTION_CANCEL)
            )
        }
    }
}
