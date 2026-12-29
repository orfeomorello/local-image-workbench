package com.localimage.workbench

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

/** Icona vettoriale simmetrica del simbolo di riciclo (3 frecce) per riusare immagini o seed. */
val RecycleIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Recycle",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(7.3f, 8.8f); lineTo(9.4f, 10.0f); lineTo(12.0f, 5.5f); lineTo(13.6f, 8.3f)
            lineTo(11.9f, 9.3f); lineTo(16.6f, 9.7f); lineTo(16.0f, 5.1f); lineTo(14.6f, 5.9f)
            lineTo(13.1f, 3.3f); lineTo(10.9f, 3.3f); close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(17.9f, 10.88f); lineTo(15.81f, 12.1f); lineTo(18.41f, 16.6f); lineTo(15.18f, 16.59f)
            lineTo(15.17f, 14.61f); lineTo(12.47f, 18.48f); lineTo(16.75f, 20.26f); lineTo(16.76f, 18.65f)
            lineTo(19.76f, 18.65f); lineTo(20.86f, 16.75f); close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(10.8f, 19.02f); lineTo(10.79f, 16.6f); lineTo(5.59f, 16.6f); lineTo(7.22f, 13.81f)
            lineTo(8.93f, 14.79f); lineTo(6.93f, 10.52f); lineTo(3.25f, 13.34f); lineTo(4.64f, 14.15f)
            lineTo(3.14f, 16.75f); lineTo(4.24f, 18.65f); close()
        }
    }.build()
}

/** Icona stelle AI (✨) per la scheda Genera, ben distinta dalla matita dell'Editor. */
val SparklesIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "Sparkles",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black)) {
            moveTo(10f, 3f); lineTo(11.8f, 10.2f); lineTo(19f, 12f); lineTo(11.8f, 13.8f)
            lineTo(10f, 21f); lineTo(8.2f, 13.8f); lineTo(1f, 12f); lineTo(8.2f, 10.2f); close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(18.5f, 2f); lineTo(19.3f, 4.7f); lineTo(22f, 5.5f); lineTo(19.3f, 6.3f)
            lineTo(18.5f, 9f); lineTo(17.7f, 6.3f); lineTo(15f, 5.5f); lineTo(17.7f, 4.7f); close()
        }
        path(fill = SolidColor(Color.Black)) {
            moveTo(19f, 15f); lineTo(19.6f, 16.9f); lineTo(21.5f, 17.5f); lineTo(19.6f, 18.1f)
            lineTo(19f, 20f); lineTo(18.4f, 18.1f); lineTo(16.5f, 17.5f); lineTo(18.4f, 16.9f); close()
        }
    }.build()
}

/** Icona formato quadrato (1:1). */
val AspectSquareIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "AspectSquare",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            moveTo(4f, 4f); lineTo(20f, 4f); lineTo(20f, 20f); lineTo(4f, 20f); close()
            moveTo(6f, 6f); lineTo(18f, 6f); lineTo(18f, 18f); lineTo(6f, 18f); close()
        }
    }.build()
}

/** Icona formato verticale (3:4). */
val AspectPortraitIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "AspectPortrait",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            moveTo(6f, 3f); lineTo(18f, 3f); lineTo(18f, 21f); lineTo(6f, 21f); close()
            moveTo(8f, 5f); lineTo(16f, 5f); lineTo(16f, 19f); lineTo(8f, 19f); close()
        }
    }.build()
}

/** Icona formato orizzontale (4:3). */
val AspectLandscapeIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "AspectLandscape",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).apply {
        path(fill = SolidColor(Color.Black), pathFillType = PathFillType.EvenOdd) {
            moveTo(3f, 6f); lineTo(21f, 6f); lineTo(21f, 18f); lineTo(3f, 18f); close()
            moveTo(5f, 8f); lineTo(19f, 8f); lineTo(19f, 16f); lineTo(5f, 16f); close()
        }
    }.build()
}

/** Elemento della cronologia effimera di sessione (solo RAM). */
data class SessionItem(
    val id: String,
    val bitmap: Bitmap,
    val prompt: String,
    val seed: Long,
    val width: Int,
    val height: Int,
    val variant: String,
    val backend: String,
    val createdAt: Long,
)

data class ResolutionPreset(val label: String, val width: Int, val height: Int)

val RESOLUTION_PRESETS: List<ResolutionPreset> = listOf(
    ResolutionPreset("256 × 256", 256, 256),
    ResolutionPreset("320 × 320", 320, 320),
    ResolutionPreset("384 × 384", 384, 384),
    ResolutionPreset("512 × 512", 512, 512),
    ResolutionPreset("384 × 512", 384, 512),
    ResolutionPreset("512 × 384", 512, 384),
    ResolutionPreset("512 × 768", 512, 768),
    ResolutionPreset("768 × 512", 768, 512),
    ResolutionPreset("768 × 768", 768, 768),
    ResolutionPreset("1024 × 1024", 1024, 1024),
)

fun roundTo32(value: Int, minVal: Int = 256, maxVal: Int = 1024): Int {
    val clamped = value.coerceIn(minVal, maxVal)
    return (((clamped + 16) / 32) * 32).coerceIn(minVal, maxVal)
}

fun matchAspectRatio(srcW: Int, srcH: Int, targetMax: Int): Pair<Int, Int> {
    if (srcW <= 0 || srcH <= 0) return targetMax to targetMax
    return if (srcW >= srcH) {
        val w = roundTo32(targetMax)
        val h = roundTo32((w.toFloat() * srcH / srcW).roundToInt())
        w to h
    } else {
        val h = roundTo32(targetMax)
        val w = roundTo32((h.toFloat() * srcW / srcH).roundToInt())
        w to h
    }
}

/** Sovrascrive i pixel in RAM e rilascia subito il Bitmap nativo. */
fun wipeBitmap(bitmap: Bitmap?) {
    if (bitmap == null || bitmap.isRecycled) return
    if (bitmap.isMutable) {
        runCatching { bitmap.eraseColor(0) }
    }
    runCatching { bitmap.recycle() }
}

/** Codifica il Bitmap in PNG (in RAM). I metadati vengono rimossi da stripPngMetadata. */
fun pngOf(bitmap: Bitmap): ByteArray {
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
    return out.toByteArray()
}

/** Crea una miniatura PNG in RAM (max [maxDim] px) e azzera il Bitmap temporaneo. */
fun thumbnailPngOf(bitmap: Bitmap, maxDim: Int = 160): ByteArray {
    val w = bitmap.width
    val h = bitmap.height
    if (w <= 0 || h <= 0) return ByteArray(0)
    val scale = minOf(1f, maxDim.toFloat() / max(w, h).toFloat())
    val tw = (w * scale).roundToInt().coerceAtLeast(1)
    val th = (h * scale).roundToInt().coerceAtLeast(1)
    val scaled = Bitmap.createScaledBitmap(bitmap, tw, th, true)
    return try {
        pngOf(scaled)
    } finally {
        if (scaled !== bitmap) wipeBitmap(scaled)
    }
}

/** Activity ospite del context corrente (per BiometricPrompt e cambio lingua). */
tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

/** Testo localizzato per un evento di progresso del motore nativo. */
fun progressText(ctx: Context, p: InferenceProgress): String = when (p.stage) {
    InferenceService.STAGE_BACKEND -> ctx.getString(R.string.backend_active_label, p.detail.substringAfter('|', p.detail))
    "probe" -> if (p.detail.isNotBlank()) ctx.getString(R.string.notif_backend, p.detail) else ctx.getString(R.string.status_generating)
    "sampling" -> ctx.getString(R.string.stage_sampling) + " " + ctx.getString(R.string.notif_progress, p.completed, p.total)
    "loading" -> ctx.getString(R.string.stage_loading) + " " + ctx.getString(R.string.notif_progress, p.completed, p.total)
    "cancel" -> ctx.getString(R.string.notif_cancelling)
    "thermal" -> ctx.getString(R.string.thermal_severe)
    else -> ctx.getString(R.string.stage_other)
}

/** Card chiara quando mancano i modelli necessari per la modalità scelta, con 1-tap verso Modelli. */
@Composable
fun MissingModelsCard(
    modeName: String,
    missing: List<ModelEntry>,
    onOpenModels: () -> Unit,
) {
    if (missing.isEmpty()) return
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.35f)),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(Icons.Filled.Warning, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Text(stringResource(R.string.missing_models_title), style = MaterialTheme.typography.titleSmall)
            }
            Text(
                stringResource(R.string.missing_models_body, modeName, missing.size),
                style = MaterialTheme.typography.bodySmall,
            )
            missing.forEach { entry ->
                Text("• ${entry.label}", style = MaterialTheme.typography.labelSmall)
            }
            FilledTonalButton(onClick = onOpenModels) {
                Text(stringResource(R.string.go_to_models_button))
            }
        }
    }
}

/** Sezione risultato condivisa: progresso pulito, anteprima, azioni rapide (Vault dialog, export, riusa seed), cronologia RAM. */
@Composable
fun ResultSection(
    bitmap: Bitmap?,
    busy: Boolean,
    progress: InferenceProgress?,
    placeholder: String,
    activeBackend: String = "",
    stageStartMs: Long = 0L,
    activeItem: SessionItem? = null,
    history: List<SessionItem> = emptyList(),
    onSelectHistory: (SessionItem) -> Unit = {},
    onReuseSeed: (Long) -> Unit = {},
    continueEditLabel: String? = null,
    continueEditIcon: ImageVector = Icons.Filled.Edit,
    onContinueEdit: (() -> Unit)? = null,
    onCancel: () -> Unit,
    onClearRam: () -> Unit,
    onSaveVault: (ttlSeconds: Long) -> Unit,
    onExportResult: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val currentBitmap by rememberUpdatedState(bitmap)
    var showSaveVaultDialog by remember { mutableStateOf(false) }
    var selectedTtl by remember { mutableLongStateOf(0L) }
    var showExportWarning by remember { mutableStateOf(false) }
    var showZoomViewer by remember { mutableStateOf(false) }

    // Export esplicito via SAF (CreateDocument): file NON cifrato, confermato dall'utente.
    val createDoc = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        val bmp = currentBitmap
        if (uri != null && bmp != null) {
            val ok = runCatching {
                val bytes = stripPngMetadata(pngOf(bmp))
                try {
                    ctx.contentResolver.openOutputStream(uri)?.use { out -> out.write(bytes) }
                        ?: error("output stream non disponibile")
                } finally {
                    bytes.fill(0)
                }
            }.isSuccess
            onExportResult(ok)
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (busy) {
            Card(
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val lifecycleOwner = LocalLifecycleOwner.current
                    var nowMs by remember(busy, stageStartMs) { mutableLongStateOf(System.currentTimeMillis()) }
                    LaunchedEffect(busy, stageStartMs, lifecycleOwner) {
                        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                            while (busy) {
                                nowMs = System.currentTimeMillis()
                                delay(1000L)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.status_generating), style = MaterialTheme.typography.titleSmall)
                        if (activeBackend.isNotBlank()) {
                            Badge(activeBackend)
                        }
                    }
                    val p = progress
                    if (p != null && p.total > 0) {
                        val frac = (p.completed.toFloat() / p.total.toFloat()).coerceIn(0f, 1f)
                        LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth())
                    } else {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    val baseTxt = p?.let { progressText(ctx, it) } ?: stringResource(R.string.result_waiting)
                    val elapsedMs = if (stageStartMs > 0L) (nowMs - stageStartMs).coerceAtLeast(0L) else 0L
                    val etaTxt = if (p != null && p.stage == "sampling" && elapsedMs >= 1000L) {
                        val eta = HardwareProfiler.estimateRemainingSeconds(elapsedMs, p.completed, p.total)
                        if (eta != null) " · " + stringResource(R.string.eta_format, elapsedMs / 1000L, eta)
                        else " · " + stringResource(R.string.elapsed_only_format, elapsedMs / 1000L)
                    } else if (elapsedMs >= 1000L) {
                        " · " + stringResource(R.string.elapsed_only_format, elapsedMs / 1000L)
                    } else ""
                    Text(baseTxt + etaTxt, style = MaterialTheme.typography.bodySmall)
                    OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.cancel_button)) }
                }
            }
        }

        if (bitmap != null && !bitmap.isRecycled) {
            val ratio = (bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1).toFloat()).coerceIn(0.55f, 1.85f)
            Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(ratio)
                            .heightIn(min = 240.dp, max = 420.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xFF0A0D12))
                            .clickable { showZoomViewer = true },
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(
                            bitmap.asImageBitmap(),
                            contentDescription = stringResource(R.string.result_heading),
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize(),
                        )
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Color.Black.copy(alpha = 0.62f),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(8.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Icon(
                                    Icons.Filled.Search,
                                    contentDescription = stringResource(R.string.zoom_tap_hint),
                                    tint = Color.White,
                                    modifier = Modifier.size(14.dp),
                                )
                                Text(
                                    stringResource(R.string.zoom_tap_hint),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                )
                            }
                        }
                    }
                    activeItem?.let { item ->
                        Row(
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                stringResource(
                                    R.string.result_meta_line,
                                    item.width,
                                    item.height,
                                    item.backend.ifBlank { "Turbo" },
                                    item.seed,
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                onClick = { onReuseSeed(item.seed) },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            ) {
                                Icon(RecycleIcon, contentDescription = null, modifier = Modifier.size(15.dp))
                                Text(" " + stringResource(R.string.reuse_seed_button))
                            }
                        }
                    }
                    if (continueEditLabel != null && onContinueEdit != null) {
                        FilledTonalButton(
                            onClick = onContinueEdit,
                            enabled = !busy,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(continueEditIcon, contentDescription = null, modifier = Modifier.size(18.dp))
                            Text("  $continueEditLabel")
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Button(
                            onClick = {
                                selectedTtl = 0L
                                showSaveVaultDialog = true
                            },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.save_vault_button))
                        }
                        OutlinedButton(
                            onClick = { showExportWarning = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(stringResource(R.string.export_png_button))
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(onClick = onClearRam) {
                            Text(stringResource(R.string.clear_ram_button))
                        }
                    }
                }
            }
        } else if (!busy) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                tonalElevation = 1.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    placeholder,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(20.dp),
                )
            }
        }

        if (history.isNotEmpty()) {
            Text(
                stringResource(R.string.session_history_heading, history.size),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                history.forEach { item ->
                    if (!item.bitmap.isRecycled) {
                        val selected = activeItem?.id == item.id
                        Card(
                            shape = RoundedCornerShape(10.dp),
                            border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                            modifier = Modifier.size(64.dp).clickable { onSelectHistory(item) },
                        ) {
                            Image(
                                bitmap = item.bitmap.asImageBitmap(),
                                contentDescription = stringResource(R.string.result_heading),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }
    }

    if (showSaveVaultDialog) {
        AlertDialog(
            onDismissRequest = { showSaveVaultDialog = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(R.string.vault_save_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(stringResource(R.string.vault_save_dialog_body), style = MaterialTheme.typography.bodySmall)
                    Row(
                        modifier = Modifier.horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        val choices = listOf(
                            0L to R.string.vault_ttl_never,
                            300L to R.string.vault_ttl_5m,
                            3600L to R.string.vault_ttl_1h,
                            86400L to R.string.vault_ttl_24h,
                        )
                        choices.forEach { (ttl, labelRes) ->
                            FilterChip(
                                selected = selectedTtl == ttl,
                                onClick = { selectedTtl = ttl },
                                label = { Text(stringResource(labelRes)) },
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    showSaveVaultDialog = false
                    onSaveVault(selectedTtl)
                }) { Text(stringResource(R.string.confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showSaveVaultDialog = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }

    if (showExportWarning) {
        AlertDialog(
            onDismissRequest = { showExportWarning = false },
            properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
            title = { Text(stringResource(R.string.export_warning_title)) },
            text = { Text(stringResource(R.string.export_warning_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showExportWarning = false
                    createDoc.launch("local_image_" + System.currentTimeMillis() + ".png")
                }) { Text(stringResource(R.string.export_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showExportWarning = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
    if (showZoomViewer && bitmap != null && !bitmap.isRecycled) {
        val header = activeItem?.let {
            "${it.width}×${it.height} · ${stringResource(R.string.zoom_viewer_ram_note)}"
        } ?: "${bitmap.width}×${bitmap.height} · ${stringResource(R.string.zoom_viewer_ram_note)}"
        ZoomableImageDialog(
            bitmap = bitmap,
            title = header,
            onDismiss = { showZoomViewer = false },
        )
    }
}

/**
 * Visualizzatore a schermo intero solo in RAM (FLAG_SECURE attivo, nessun file su disco):
 * supporta pinch-to-zoom con due dita, trascinamento, doppio tap (1x <-> 2.5x) e pulsanti - / Reset / +.
 */
@Composable
fun ZoomableImageDialog(
    bitmap: Bitmap,
    title: String,
    onDismiss: () -> Unit,
) {
    if (bitmap.isRecycled) return
    var scale by remember(bitmap) { mutableFloatStateOf(1f) }
    var offset by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }

    fun clampOffset(raw: Offset, s: Float): Offset {
        if (s <= 1f || boxSize.width <= 0 || boxSize.height <= 0) return Offset.Zero
        val maxX = (boxSize.width * (s - 1f)) / 2f
        val maxY = (boxSize.height * (s - 1f)) / 2f
        return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
    }

    fun applyScale(newScale: Float) {
        val clamped = newScale.coerceIn(1f, 8f)
        scale = clamped
        offset = if (clamped <= 1.01f) Offset.Zero else clampOffset(offset, clamped)
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            securePolicy = SecureFlagPolicy.SecureOn,
            usePlatformDefaultWidth = false,
        ),
    ) {
        Surface(
            color = Color(0xFF07090D),
            modifier = Modifier.fillMaxSize(),
        ) {
            Column(Modifier.fillMaxSize()) {
                // Barra superiore: info + chiudi
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF10151F))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        title,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color.White,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            Icons.Filled.Close,
                            contentDescription = stringResource(R.string.privacy_close),
                            tint = Color.White,
                        )
                    }
                }

                // Area immagine con pinch-to-zoom, pan e doppio tap
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .clipToBounds()
                        .onSizeChanged { boxSize = it }
                        .pointerInput(bitmap) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.15f) {
                                        scale = 1f
                                        offset = Offset.Zero
                                    } else {
                                        applyScale(2.5f)
                                    }
                                },
                            )
                        }
                        .pointerInput(bitmap) {
                            detectTransformGestures { _, pan, zoom, _ ->
                                val nextScale = (scale * zoom).coerceIn(1f, 8f)
                                val nextOffset = if (nextScale <= 1.01f) {
                                    Offset.Zero
                                } else {
                                    clampOffset(offset + pan, nextScale)
                                }
                                scale = nextScale
                                offset = nextOffset
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (!bitmap.isRecycled) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = title,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp)
                                .graphicsLayer(
                                    scaleX = scale,
                                    scaleY = scale,
                                    translationX = offset.x,
                                    translationY = offset.y,
                                ),
                        )
                    }
                }

                // Barra inferiore con controlli rapidi - / % / +
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(Color(0xFF10151F))
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilledTonalButton(
                        onClick = { applyScale(scale / 1.5f) },
                        enabled = scale > 1.01f,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                    ) {
                        Text("−", style = MaterialTheme.typography.titleMedium)
                    }
                    OutlinedButton(
                        onClick = {
                            scale = 1f
                            offset = Offset.Zero
                        },
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    ) {
                        Text("${(scale * 100).roundToInt()}% · ${stringResource(R.string.zoom_reset)}")
                    }
                    FilledTonalButton(
                        onClick = { applyScale(scale * 1.5f) },
                        enabled = scale < 7.99f,
                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                    ) {
                        Text("+", style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

/** Piccolo badge testuale arrotondato. */
@Composable
fun Badge(text: String) {
    Surface(
        shape = RoundedCornerShape(999.dp),
        tonalElevation = 3.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Text(
            text,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            style = MaterialTheme.typography.labelSmall,
        )
    }
}
