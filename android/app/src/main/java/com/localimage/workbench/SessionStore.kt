package com.localimage.workbench

import android.content.Context
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.UUID

/** Metadati dell'immagine restituita da :inference (usati anche al re-attach dopo blocco schermo). */
data class InferenceResultMeta(
    val width: Int,
    val height: Int,
    val seed: Long,
    val variant: String,
    val backend: String,
    val prompt: String,
)

/**
 * Stato di sessione volatile a livello di processo UI (100% in RAM, nessun file su disco).
 *
 * Sopravvive a blocco/sblocco schermo, rotazione e ricreazione di MainActivity senza perdere
 * la generazione in corso, la cronologia effimera o le immagini di riferimento dell'Editor.
 * Viene azzerato completamente da [wipeAll] (Azzera sessione / Panic Wipe / Auto-wipe / uscita).
 */
object SessionStore {
    const val MAX_SESSION_HISTORY = 5

    var tab by mutableIntStateOf(0)
    var showSettings by mutableStateOf(false)
    var resetKey by mutableIntStateOf(0)

    var bannerText by mutableStateOf<String?>(null)
    var bannerIsError by mutableStateOf(false)

    var busy by mutableStateOf(false)
    var progress by mutableStateOf<InferenceProgress?>(null)
    var currentStage by mutableStateOf("")
    var stageStartMs by mutableLongStateOf(0L)
    var lastLaunchMs by mutableLongStateOf(0L)
    var lastActiveBackend by mutableStateOf("")

    var activeProfile by mutableStateOf<HardwareProfile?>(null)
    var forceCpuFallback by mutableStateOf(false)

    var backendInitialized by mutableStateOf(false)
    var activeBackendBadge by mutableStateOf("")
    var activeBackendDetail by mutableStateOf("")

    // Metadati dell'ultima richiesta lanciata (per ricostruire SessionItem anche dopo re-attach).
    var activePrompt by mutableStateOf("")
    var activeSeed by mutableLongStateOf(-1L)
    var activeWidth by mutableIntStateOf(0)
    var activeHeight by mutableIntStateOf(0)
    var activeVariant by mutableStateOf(InferenceService.VARIANT_TURBO)

    val sessionHistory = mutableStateListOf<SessionItem>()
    var activeItem by mutableStateOf<SessionItem?>(null)

    var reusedSeedEvent by mutableStateOf<Pair<Long, Int>?>(null)
    var seedSeq by mutableIntStateOf(0)

    var pendingEditBitmapEvent by mutableStateOf<Pair<Bitmap, Int>?>(null)
    var editSeq by mutableIntStateOf(0)

    // Stato Editor e prompt in RAM: sopravvivono a blocco schermo e cambio scheda, azzerati da wipeAll().
    var t2iPrompt by mutableStateOf("")
    var t2iNegative by mutableStateOf("")
    var editorInstruction by mutableStateOf("")
    var editorNegative by mutableStateOf("")
    val editorRefs = mutableStateListOf<RefImage>()
    var editorMaskStrokes by mutableStateOf<List<MaskStroke>>(emptyList())
    var editorInpaintStrength by mutableFloatStateOf(0.9f)

    fun initSessionIfNeeded(
        ctx: Context,
        profile: HardwareProfile,
        forceCpu: Boolean,
        initialNotice: String?,
    ) {
        if (activeProfile == null || initialNotice != null) {
            activeProfile = profile
        }
        forceCpuFallback = forceCpu
        initBackendIfNeeded(ctx, activeProfile ?: profile, forceCpu)
        if (initialNotice != null && bannerText == null) {
            showMessage(initialNotice, isError = true)
        }
    }

    fun applyForceCpu(ctx: Context, settings: Settings, profile: HardwareProfile, enabled: Boolean) {
        forceCpuFallback = enabled
        settings.forceCpuFallback = enabled
        if (enabled) {
            activeBackendBadge = ctx.getString(R.string.backend_cpu_safe_badge)
            activeBackendDetail = ctx.getString(R.string.backend_cpu_safe_detail)
        } else {
            lastActiveBackend = ""
            activeBackendBadge = ctx.getString(
                if (profile.vulkan12) R.string.backend_pending_vulkan else R.string.backend_pending_cpu
            )
            activeBackendDetail = ctx.getString(R.string.backend_not_yet_probed)
        }
    }

    fun handleProgress(p: InferenceProgress) {
        if (p.stage == "probe" && p.detail.isNotBlank()) {
            lastActiveBackend = p.detail
        }
        if (p.stage == InferenceService.STAGE_BACKEND) {
            activeBackendBadge = p.detail.substringBefore('|', p.detail)
            activeBackendDetail = p.detail.substringAfter('|', p.detail)
            lastActiveBackend = activeBackendBadge
        }
        if (p.stage != currentStage) {
            currentStage = p.stage
            stageStartMs = System.currentTimeMillis()
        }
        progress = p
    }

    fun handleDone(ctx: Context, bmp: Bitmap?, meta: InferenceResultMeta, recovered: Boolean) {
        busy = false
        progress = null
        stageStartMs = 0L
        if (bmp != null) {
            if (meta.backend.isNotBlank()) {
                activeBackendBadge = meta.backend
                lastActiveBackend = meta.backend
            }
            recordCompleted(bmp, meta)
            showMessage(
                ctx.getString(if (recovered) R.string.status_result_recovered else R.string.status_completed),
                isError = false,
            )
        } else {
            showMessage(ctx.getString(R.string.status_decode_failed), isError = true)
        }
    }

    fun handleError(msg: String) {
        busy = false
        progress = null
        stageStartMs = 0L
        showMessage(msg, isError = true)
    }

    fun initBackendIfNeeded(ctx: Context, profile: HardwareProfile, forceCpu: Boolean) {
        if (!backendInitialized || (!busy && lastActiveBackend.isBlank())) {
            backendInitialized = true
            if (forceCpu) {
                activeBackendBadge = ctx.getString(R.string.backend_cpu_safe_badge)
                activeBackendDetail = ctx.getString(R.string.backend_cpu_safe_detail)
            } else {
                activeBackendBadge = ctx.getString(
                    if (profile.vulkan12) R.string.backend_pending_vulkan else R.string.backend_pending_cpu
                )
                activeBackendDetail = ctx.getString(R.string.backend_not_yet_probed)
            }
        }
    }

    fun showMessage(msg: String?, isError: Boolean = false) {
        bannerText = msg
        bannerIsError = isError
    }

    fun recordCompleted(bmp: Bitmap, meta: InferenceResultMeta): SessionItem {
        val item = SessionItem(
            id = UUID.randomUUID().toString(),
            bitmap = bmp,
            prompt = meta.prompt.ifBlank { activePrompt },
            seed = if (meta.seed >= 0L) meta.seed else activeSeed,
            width = if (meta.width > 0) meta.width else bmp.width,
            height = if (meta.height > 0) meta.height else bmp.height,
            variant = meta.variant.ifBlank { activeVariant },
            backend = meta.backend.ifBlank { activeBackendBadge },
            createdAt = System.currentTimeMillis(),
        )
        sessionHistory.add(0, item)
        while (sessionHistory.size > MAX_SESSION_HISTORY) {
            val evicted = sessionHistory.removeAt(sessionHistory.lastIndex)
            wipeBitmap(evicted.bitmap)
        }
        activeItem = item
        return item
    }

    fun clearActiveFromRam() {
        val current = activeItem ?: return
        sessionHistory.removeAll { it.id == current.id }
        wipeBitmap(current.bitmap)
        activeItem = sessionHistory.firstOrNull()
    }

    fun clearPrompts() {
        t2iPrompt = ""
        t2iNegative = ""
        editorInstruction = ""
        editorNegative = ""
        activePrompt = ""
    }

    fun clearEditorRefs() {
        editorRefs.forEach { it.wipe() }
        editorRefs.clear()
        editorMaskStrokes = emptyList()
    }

    /** Azzera tutti i Bitmap, riferimenti, prompt e stato di sessione in RAM (Zero-Trace). */
    fun wipeAll() {
        val current = activeItem
        if (current != null && sessionHistory.none { it.id == current.id }) {
            wipeBitmap(current.bitmap)
        }
        sessionHistory.forEach { wipeBitmap(it.bitmap) }
        sessionHistory.clear()
        activeItem = null
        pendingEditBitmapEvent?.let { wipeBitmap(it.first) }
        pendingEditBitmapEvent = null
        clearEditorRefs()
        t2iPrompt = ""
        t2iNegative = ""
        editorInstruction = ""
        editorNegative = ""
        activePrompt = ""
        busy = false
        progress = null
        currentStage = ""
        stageStartMs = 0L
        resetKey++
    }
}
