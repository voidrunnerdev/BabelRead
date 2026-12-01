package com.example.service

import android.graphics.Color
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AotInpainterEngineTest {

    @Test
    fun clusterRegions_mergesStackedCaptionLinesAndKeepsDistantPanelsSeparate() {
        val regions = listOf(
            Rect(50, 400, 320, 425),
            Rect(50, 432, 340, 458),
            Rect(50, 464, 240, 488),
            Rect(600, 400, 920, 430)
        )
        val clusters = AotInpaintSupport.clusterRegions(regions, imageWidth = 1000, imageHeight = 631)
        assertEquals(2, clusters.size)
        val left = clusters.minByOrNull { it.left }!!
        val right = clusters.maxByOrNull { it.left }!!
        assertEquals(Rect(50, 400, 340, 488), left)
        assertEquals(Rect(600, 400, 920, 430), right)
    }

    @Test
    fun planCrop_producesMultiplesOfEightAndCapsAt512() {
        val plan = AotInpaintSupport.planCrop(
            cluster = Rect(10, 10, 700, 300),
            imageWidth = 1000,
            imageHeight = 631
        )
        assertNotNull(plan)
        assertEquals(0, plan!!.modelWidth % 8)
        assertEquals(0, plan.modelHeight % 8)
        assertTrue(plan.modelWidth <= 384)
        assertTrue(plan.modelHeight <= 384)
        assertTrue(plan.scale < 1.0f)
    }

    @Test
    fun buildStrokeMask_marksOutlinedWhiteTextAndPreservesNonTextPixels() {
        val w = 80
        val h = 60
        // Mid-tone artwork background (skin/brown)
        val pixels = IntArray(w * h) { Color.rgb(165, 110, 85) }
        // Draw a white outlined letter stroke inside [20..50, 20..36]
        for (y in 22..34) {
            for (x in 24..46) {
                val isBorder = y == 22 || y == 34 || x == 24 || x == 46
                val isCore = y in 24..32 && x in 26..44
                if (isBorder) pixels[y * w + x] = Color.rgb(15, 15, 15)
                else if (isCore) pixels[y * w + x] = Color.rgb(252, 252, 252)
            }
        }
        val mask = AotInpaintSupport.buildStrokeMask(pixels, w, h, listOf(Rect(20, 20, 50, 36)))
        // Center of white letter must be masked
        assertTrue(mask[28 * w + 35])
        // Corners far from ROI must remain 100% untouched
        assertFalse(mask[2 * w + 2])
        assertFalse(mask[(h - 2) * w + (w - 2)])
    }

    @Test
    fun packAndUnpack_roundTripsUnmaskedPixelsAndZerosMaskedPixels() {
        val w = 12
        val h = 10
        val modelW = 16
        val modelH = 16
        val pixels = IntArray(w * h) { Color.rgb(64, 128, 220) }
        val mask = BooleanArray(w * h) { false }
        mask[3 * w + 4] = true

        val (imgBuf, mskBuf) = AotInpaintSupport.packInputs(pixels, mask, w, h, modelW, modelH)
        val plane = modelW * modelH
        // Masked pixel must be zeroed in image buffer and 1.0 in mask buffer
        val maskedIdx = 3 * modelW + 4
        assertEquals(1f, mskBuf[maskedIdx], 1e-6f)
        assertEquals(0f, imgBuf[maskedIdx], 1e-6f)
        assertEquals(0f, imgBuf[plane + maskedIdx], 1e-6f)
        assertEquals(0f, imgBuf[2 * plane + maskedIdx], 1e-6f)

        // Unmasked pixel round-trip
        val unpacked = AotInpaintSupport.unpackOutput(imgBuf, w, h, modelW, modelH)
        val px = unpacked[1 * w + 1]
        assertEquals(64, Color.red(px))
        assertEquals(128, Color.green(px))
        assertEquals(220, Color.blue(px))
    }
}
