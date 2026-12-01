package com.example.util

import android.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OriginalTextStyleSamplerTest {

    private fun rgb(r: Int, g: Int, b: Int): Int =
        (0xFF shl 24) or ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)

    private fun drawWordWithOutline(
        width: Int,
        height: Int,
        bgColor: Int,
        fillColor: Int,
        outlineColor: Int
    ): IntArray {
        val pixels = IntArray(width * height) { bgColor }
        fun fillRect(x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            for (y in y0.coerceAtLeast(0)..y1.coerceAtMost(height - 1)) {
                val off = y * width
                for (x in x0.coerceAtLeast(0)..x1.coerceAtMost(width - 1)) {
                    pixels[off + x] = color
                }
            }
        }
        // Draw a 6-letter word with realistic kerning so outer halos merge into a word contour
        // while inner glyph cores remain distinct connected components.
        for (i in 0 until 6) {
            val gx = 12 + i * 13
            val gy = 16
            fillRect(gx - 3, gy - 3, gx + 10, gy + 17, outlineColor)
        }
        for (i in 0 until 6) {
            val gx = 12 + i * 13
            val gy = 16
            fillRect(gx, gy, gx + 7, gy + 14, fillColor)
        }
        return pixels
    }

    @Test
    fun detectsBlackTextWithWhiteHaloOnDarkBackground() {
        val pixels = drawWordWithOutline(
            width = 140,
            height = 50,
            bgColor = rgb(30, 30, 40),
            fillColor = Color.BLACK,
            outlineColor = Color.WHITE
        )
        val style = OriginalTextStyleSampler.classifyPixels(pixels, 140, 50)
        assertEquals(Color.BLACK, style.textColor)
        assertEquals(Color.WHITE, style.outlineColor)
    }

    @Test
    fun detectsWhiteTextWithBlackOutlineOnGrayBackground() {
        val pixels = drawWordWithOutline(
            width = 140,
            height = 50,
            bgColor = rgb(120, 140, 160),
            fillColor = Color.WHITE,
            outlineColor = Color.BLACK
        )
        val style = OriginalTextStyleSampler.classifyPixels(pixels, 140, 50)
        assertEquals(Color.WHITE, style.textColor)
        assertEquals(Color.BLACK, style.outlineColor)
    }

    @Test
    fun detectsLeftAlignedLabelLines() {
        assertTrue(OriginalTextStyleSampler.detectLeftAlignedLabel("ROLE: STUDENT COUNCIL PRESIDENT"))
        assertTrue(OriginalTextStyleSampler.detectLeftAlignedLabel("NOTES: PREGNANT"))
        assertFalse(OriginalTextStyleSampler.detectLeftAlignedLabel("I want to spend some more time alone"))
    }
}
