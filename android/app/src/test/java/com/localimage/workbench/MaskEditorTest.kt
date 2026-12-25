package com.localimage.workbench

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MaskEditorTest {
    @Test
    fun rasterize_emptyReturnsAllZero() {
        val out = MaskRasterizer.rasterize(emptyList(), 64, 64)
        assertEquals(64 * 64, out.size)
        assertTrue(out.all { it == 0.toByte() })
    }

    @Test
    fun rasterize_strokePaintsAndEraserClears() {
        val stroke = MaskStroke(
            points = listOf(0.5f to 0.5f),
            radiusFrac = 0.25f,
            erase = false,
        )
        val painted = MaskRasterizer.rasterize(listOf(stroke), 64, 64)
        // Centro (32, 32) deve essere 255, angolo (0, 0) deve rimanere 0.
        assertEquals(255.toByte(), painted[32 * 64 + 32])
        assertEquals(0.toByte(), painted[0])

        val eraseStroke = MaskStroke(
            points = listOf(0.5f to 0.5f),
            radiusFrac = 0.25f,
            erase = true,
        )
        val erased = MaskRasterizer.rasterize(listOf(stroke, eraseStroke), 64, 64)
        assertTrue(erased.all { it == 0.toByte() })
    }
}
