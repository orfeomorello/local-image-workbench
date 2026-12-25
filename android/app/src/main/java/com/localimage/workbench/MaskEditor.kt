package com.localimage.workbench

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Tratto normalizzato (coordinate 0..1) per il pennello maschera inpainting. */
data class MaskStroke(
    val points: List<Pair<Float, Float>>,
    val radiusFrac: Float,
    val erase: Boolean = false,
)

/** Rasterizzatore puro in RAM per maschere 1-canale U8 (0 = mantieni, 255 = modifica). */
object MaskRasterizer {
    fun rasterize(strokes: List<MaskStroke>, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height)
        if (width <= 0 || height <= 0 || strokes.isEmpty()) return out
        val minDim = min(width, height).toFloat()
        for (stroke in strokes) {
            if (stroke.points.isEmpty()) continue
            val r = max(1f, stroke.radiusFrac * minDim)
            val fill = if (stroke.erase) 0.toByte() else 255.toByte()
            if (stroke.points.size == 1) {
                val (nx, ny) = stroke.points[0]
                paintDisc(out, width, height, nx * width, ny * height, r, fill)
            } else {
                for (i in 0 until stroke.points.lastIndex) {
                    val (x0, y0) = stroke.points[i]
                    val (x1, y1) = stroke.points[i + 1]
                    val px0 = x0 * width
                    val py0 = y0 * height
                    val px1 = x1 * width
                    val py1 = y1 * height
                    val dist = hypot(px1 - px0, py1 - py0)
                    val steps = max(1, ceil(dist / max(1f, r * 0.4f)).toInt())
                    for (s in 0..steps) {
                        val t = s.toFloat() / steps.toFloat()
                        paintDisc(out, width, height, px0 + (px1 - px0) * t, py0 + (py1 - py0) * t, r, fill)
                    }
                }
            }
        }
        return out
    }

    private fun paintDisc(buf: ByteArray, w: Int, h: Int, cx: Float, cy: Float, r: Float, value: Byte) {
        val r2 = r * r
        val x0 = max(0, floor(cx - r).toInt())
        val x1 = min(w - 1, ceil(cx + r).toInt())
        val y0 = max(0, floor(cy - r).toInt())
        val y1 = min(h - 1, ceil(cy + r).toInt())
        for (y in y0..y1) {
            val dy = y - cy
            val rowOff = y * w
            for (x in x0..x1) {
                val dx = x - cx
                if (dx * dx + dy * dy <= r2) {
                    buf[rowOff + x] = value
                }
            }
        }
    }
}

@Composable
fun MaskEditorDialog(
    baseBitmap: Bitmap,
    initialStrokes: List<MaskStroke>,
    initialStrength: Float,
    onApply: (strokes: List<MaskStroke>, strength: Float) -> Unit,
    onDismiss: () -> Unit,
) {
    val strokes = remember { mutableStateListOf<MaskStroke>().apply { addAll(initialStrokes) } }
    var activePoints by remember { mutableStateOf<List<Pair<Float, Float>>>(emptyList()) }
    var radiusFrac by remember { mutableFloatStateOf(0.06f) }
    var strength by remember { mutableFloatStateOf(initialStrength.coerceIn(0.5f, 1.0f)) }
    var eraser by remember { mutableStateOf(false) }
    val aspect = (baseBitmap.width.toFloat() / baseBitmap.height.coerceAtLeast(1)).coerceIn(0.4f, 2.5f)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn, usePlatformDefaultWidth = false),
    ) {
        Card(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.mask_dialog_title), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.mask_dialog_hint), style = MaterialTheme.typography.bodySmall)

                Box(
                    modifier = Modifier.fillMaxWidth().aspectRatio(aspect),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        bitmap = baseBitmap.asImageBitmap(),
                        contentDescription = stringResource(R.string.mask_dialog_title),
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(radiusFrac, eraser) {
                                detectTapGestures { pos ->
                                    val nx = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                    val ny = (pos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                    strokes.add(MaskStroke(listOf(nx to ny), radiusFrac, eraser))
                                }
                            }
                            .pointerInput(radiusFrac, eraser) {
                                detectDragGestures(
                                    onDragStart = { pos ->
                                        val nx = (pos.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        val ny = (pos.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        activePoints = listOf(nx to ny)
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val nx = (change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        val ny = (change.position.y / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                        activePoints = activePoints + (nx to ny)
                                    },
                                    onDragEnd = {
                                        if (activePoints.isNotEmpty()) {
                                            strokes.add(MaskStroke(activePoints, radiusFrac, eraser))
                                            activePoints = emptyList()
                                        }
                                    },
                                    onDragCancel = { activePoints = emptyList() },
                                )
                            },
                    ) {
                        val minDim = min(size.width, size.height)
                        fun drawStroke(pts: List<Pair<Float, Float>>, rFrac: Float, isErase: Boolean) {
                            if (pts.isEmpty()) return
                            val color = if (isErase) Color(0x6611161F) else Color(0x88FF4B4B)
                            val rad = max(4f, rFrac * minDim)
                            if (pts.size == 1) {
                                drawCircle(color, radius = rad, center = Offset(pts[0].first * size.width, pts[0].second * size.height))
                            } else {
                                for (i in 0 until pts.lastIndex) {
                                    drawLine(
                                        color = color,
                                        start = Offset(pts[i].first * size.width, pts[i].second * size.height),
                                        end = Offset(pts[i + 1].first * size.width, pts[i + 1].second * size.height),
                                        strokeWidth = rad * 2f,
                                        cap = StrokeCap.Round,
                                    )
                                }
                            }
                        }
                        strokes.forEach { drawStroke(it.points, it.radiusFrac, it.erase) }
                        drawStroke(activePoints, radiusFrac, eraser)
                    }
                }

                Text(
                    stringResource(R.string.mask_brush_size) + ": ${(radiusFrac * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(value = radiusFrac, onValueChange = { radiusFrac = it }, valueRange = 0.02f..0.18f)

                Text(
                    stringResource(R.string.mask_strength) + ": ${(strength * 100).roundToInt()}%",
                    style = MaterialTheme.typography.labelMedium,
                )
                Slider(value = strength, onValueChange = { strength = it }, valueRange = 0.50f..1.00f)

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = eraser,
                        onClick = { eraser = !eraser },
                        label = { Text(stringResource(R.string.mask_eraser)) },
                    )
                    OutlinedButton(
                        onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) },
                        enabled = strokes.isNotEmpty(),
                    ) { Text(stringResource(R.string.mask_undo)) }
                    OutlinedButton(
                        onClick = { strokes.clear() },
                        enabled = strokes.isNotEmpty(),
                    ) { Text(stringResource(R.string.mask_clear)) }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
                    Button(onClick = { onApply(strokes.toList(), strength) }) {
                        Text(stringResource(R.string.mask_apply))
                    }
                }
            }
        }
    }
}
