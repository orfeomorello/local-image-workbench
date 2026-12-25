package com.localimage.workbench

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Immagine di riferimento dell'editor: vive solo in RAM.
 * I pixel vengono decodificati dal Photo Picker (content://) in un Bitmap software ARGB_8888
 * e trasformati in RGBA interleaved solo al momento dell'invio al motore.
 */
class RefImage(val bitmap: Bitmap) {
    val width: Int get() = bitmap.width
    val height: Int get() = bitmap.height

    /** RGBA interleaved (4 byte per pixel), nello stesso layout U8 [4,W,H] atteso da ref_images. */
    fun toRgba(): ByteArray {
        val buf = ByteBuffer.allocate(width * height * 4)
        bitmap.copyPixelsToBuffer(buf)
        return buf.array()
    }

    fun wipe() = wipeBitmap(bitmap)
}

object RefImageLoader {
    const val MAX_REFS = 3
    private const val MAX_DIM = 1024

    /**
     * Decodifica in memoria da uri content:// senza mai copiare file temporanei su disco.
     * Ritorna null se il formato non e' leggibile.
     */
    fun load(context: Context, uri: Uri): RefImage? {
        return try {
            val source = ImageDecoder.createSource(context.contentResolver, uri)
            val decoded = ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.isMutableRequired = true
                val w = info.size.width
                val h = info.size.height
                val scale = min(1f, MAX_DIM.toFloat() / max(w, h).coerceAtLeast(1))
                if (scale < 1f) {
                    decoder.setTargetSize(
                        (w * scale).roundToInt().coerceAtLeast(1),
                        (h * scale).roundToInt().coerceAtLeast(1),
                    )
                }
            }
            val argb = if (decoded.config == Bitmap.Config.ARGB_8888 && decoded.isMutable) {
                decoded
            } else {
                val c = decoded.copy(Bitmap.Config.ARGB_8888, true)
                wipeBitmap(decoded)
                c
            }
            if (argb != null) RefImage(argb) else null
        } catch (_: Exception) {
            null
        }
    }
}
