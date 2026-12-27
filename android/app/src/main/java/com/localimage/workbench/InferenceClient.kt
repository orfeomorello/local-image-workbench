package com.localimage.workbench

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

/** Client della UI per InferenceService (IPC con Messenger + SharedMemory + watchdog anti-blocco). */
object InferenceClient {
    private const val STARTUP_WATCHDOG_MS = 15_000L

    /**
     * Avvia la generazione. Le immagini di riferimento vengono passate in RAM tramite
     * SharedMemory (nessun limite Binder da 1 MB, nessun file su disco).
     * [onLmkd] viene chiamato se il processo :inference muore (OOM/lmkd) dopo la connessione.
     */
    fun run(
        context: Context,
        request: InferenceRequest,
        onProgress: (InferenceProgress) -> Unit,
        onDone: (Bitmap?) -> Unit,
        onError: (String) -> Unit,
        onLmkd: () -> Unit,
    ) {
        val mainHandler = Handler(Looper.getMainLooper())
        var finished = false
        var connected = false
        var boundBinder: IBinder? = null
        lateinit var conn: ServiceConnection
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
            try {
                context.unbindService(conn)
            } catch (_: IllegalArgumentException) {
            }
            closeRefs()
            action()
        }

        startupWatchdog = Runnable {
            if (!finished && !connected) {
                finish { onError(context.getString(R.string.error_engine_start_failed)) }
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
                        val shm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            msg.data.getParcelable(InferenceService.EXTRA_SHM, SharedMemory::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            msg.data.getParcelable(InferenceService.EXTRA_SHM)
                        }
                        val bmp = shm?.let { decodeSharedMemory(it) }
                        finish { onDone(bmp) }
                    }
                    InferenceService.MSG_ERROR -> {
                        finish { onError(msg.obj as? String ?: context.getString(R.string.error_generic)) }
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
                    finish { onError(context.getString(R.string.error_engine_start_failed)) }
                    return
                }
                // I file descriptor (SharedMemory) non sono ammessi negli Intent di bind/startService
                // su Android recenti: viaggiano invece in un Message Messenger (transazione Binder).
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
                    finish { onError(sent.exceptionOrNull()?.message ?: context.getString(R.string.error_engine_start_failed)) }
                    return
                }
                // Il servizio ha ricevuto i propri fd duplicati: chiudiamo i riferimenti locali.
                closeRefs()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                finish {
                    if (connected) onLmkd() else onError(context.getString(R.string.error_engine_start_failed))
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                finish {
                    if (connected) onLmkd() else onError(context.getString(R.string.error_engine_start_failed))
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                finish { onError(context.getString(R.string.error_engine_start_failed)) }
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

        // Intent privo di file descriptor: solo bind/avvio del servizio; il payload va via Messenger.
        val i = Intent(context, InferenceService::class.java)

        try {
            mainHandler.postDelayed(startupWatchdog, STARTUP_WATCHDOG_MS)
            val bound = context.bindService(i, conn, Context.BIND_AUTO_CREATE)
            if (!bound) {
                finish { onError(context.getString(R.string.error_engine_start_failed)) }
                return
            }
            context.startForegroundService(i)
        } catch (e: Exception) {
            finish { onError(e.message ?: context.getString(R.string.error_engine_start_failed)) }
        }
    }

    /** Invia Panic Wipe al processo :inference (annulla e libera il contesto nativo). */
    fun panicWipe(context: Context) {
        runCatching {
            context.startService(
                Intent(context, InferenceService::class.java).setAction(InferenceService.ACTION_PANIC_WIPE)
            )
        }
    }

    /** Annulla la generazione in corso (cancellazione cooperativa lato core). */
    fun cancel(context: Context) {
        runCatching {
            context.startService(
                Intent(context, InferenceService::class.java).setAction(InferenceService.ACTION_CANCEL)
            )
        }
    }
}
