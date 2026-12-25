package com.localimage.workbench

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.delay
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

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
    "probe" -> ctx.getString(R.string.notif_backend, p.detail)
    "sampling" -> ctx.getString(R.string.stage_sampling) + " " + ctx.getString(R.string.notif_progress, p.completed, p.total)
    "loading" -> ctx.getString(R.string.stage_loading) + " " + ctx.getString(R.string.notif_progress, p.completed, p.total)
    "cancel" -> ctx.getString(R.string.notif_cancelling)
    "thermal" -> ctx.getString(R.string.thermal_severe)
    else -> ctx.getString(R.string.stage_other)
}

/** Sezione risultato condivisa: anteprima, progresso, metadata + Riusa Seed, cronologia RAM, Vault TTL, export SAF. */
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
    onCancel: () -> Unit,
    onClearRam: () -> Unit,
    onSaveVault: (ttlSeconds: Long) -> Unit,
    onExportResult: (Boolean) -> Unit,
) {
    val ctx = LocalContext.current
    val currentBitmap by rememberUpdatedState(bitmap)
    var ttlText by remember(bitmap) { mutableStateOf("") }
    var showExportWarning by remember { mutableStateOf(false) }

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

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(R.string.result_heading), style = MaterialTheme.typography.titleMedium)
        if (activeBackend.isNotBlank() && (busy || bitmap != null)) {
            Text(
                stringResource(R.string.backend_active_label, activeBackend),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        if (busy) {
            var nowMs by remember(busy, stageStartMs) { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(busy, stageStartMs) {
                while (busy) {
                    nowMs = System.currentTimeMillis()
                    delay(1000L)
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

        if (bitmap != null && !bitmap.isRecycled) {
            Card {
                Image(
                    bitmap.asImageBitmap(),
                    contentDescription = stringResource(R.string.result_heading),
                    modifier = Modifier.fillMaxWidth().heightIn(max = 420.dp),
                )
            }
            activeItem?.let { item ->
                Row(
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        stringResource(R.string.result_meta_line, item.width, item.height, item.variant, item.seed),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = { onReuseSeed(item.seed) }) {
                        Text(stringResource(R.string.reuse_seed_button))
                    }
                }
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = ttlText,
                    onValueChange = { v -> ttlText = v.filter { it.isDigit() }.take(7) },
                    label = { Text(stringResource(R.string.autodestruct_label)) },
                    singleLine = true,
                    modifier = Modifier.width(150.dp),
                )
                Button(onClick = { onSaveVault(ttlText.toLongOrNull() ?: 0L) }) {
                    Text(stringResource(R.string.save_vault_button))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { showExportWarning = true }) {
                    Text(stringResource(R.string.export_png_button))
                }
                OutlinedButton(onClick = onClearRam) { Text(stringResource(R.string.clear_ram_button)) }
            }
        } else if (!busy) {
            Text(placeholder, style = MaterialTheme.typography.bodyMedium)
        }

        if (history.isNotEmpty()) {
            Text(
                stringResource(R.string.session_history_heading, history.size),
                style = MaterialTheme.typography.labelMedium,
            )
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                history.forEach { item ->
                    if (!item.bitmap.isRecycled) {
                        val selected = activeItem?.id == item.id
                        Card(
                            border = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else null,
                            modifier = Modifier.size(64.dp).clickable { onSelectHistory(item) },
                        ) {
                            Image(
                                bitmap = item.bitmap.asImageBitmap(),
                                contentDescription = item.prompt.take(32),
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider()
    }

    if (showExportWarning) {
        AlertDialog(
            onDismissRequest = { showExportWarning = false },
            title = { Text(stringResource(R.string.export_warning_title)) },
            text = { Text(stringResource(R.string.export_warning_text)) },
            confirmButton = {
                TextButton(onClick = {
                    showExportWarning = false
                    createDoc.launch("qwen21_" + System.currentTimeMillis() + ".png")
                }) { Text(stringResource(R.string.export_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { showExportWarning = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}

/** Piccolo badge testuale arrotondato. */
@Composable
fun Badge(text: String) {
    Card {
        Text(text, modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}
