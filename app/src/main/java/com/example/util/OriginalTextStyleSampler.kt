package com.example.util

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import kotlin.math.max
import kotlin.math.min

/**
 * Samples the original manga/webtoon text block's visual style (fill color,
 * outline/halo color, and left-vs-center alignment) directly from the unmasked
 * source bitmap before inpainting erases it.
 *
 * Uses a topological 4-side-surrounded connected-component test to distinguish
 * black glyphs wrapped in a white halo from white glyphs wrapped in a black
 * outline, even over dark hair, screentones, or complex backgrounds.
 */
object OriginalTextStyleSampler {

    data class SampledTextStyle(
        val textColor: Int? = null,
        val outlineColor: Int? = null,
        val isLeftAligned: Boolean = false
    )

    private const val MAX_SAMPLE_DIM = 480
    private val LABEL_PREFIX_REGEX = Regex("^[A-Za-z0-9\\p{L}][A-Za-z0-9\\p{L}\\s\\-]{0,18}:\\s*\\S+")

    fun sample(
        bitmap: Bitmap,
        textRect: Rect,
        isBubble: Boolean,
        originalText: String
    ): SampledTextStyle {
        if (isBubble) {
            return SampledTextStyle()
        }
        val leftAlign = detectLeftAlignedLabel(originalText)
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
            return SampledTextStyle(isLeftAligned = leftAlign)
        }
        val pad = 4
        val x0 = (textRect.left - pad).coerceIn(0, bitmap.width - 1)
        val y0 = (textRect.top - pad).coerceIn(0, bitmap.height - 1)
        val x1 = (textRect.right + pad).coerceIn(x0 + 1, bitmap.width)
        val y1 = (textRect.bottom + pad).coerceIn(y0 + 1, bitmap.height)
        val srcW = x1 - x0
        val srcH = y1 - y0
        if (srcW < 8 || srcH < 8) {
            return SampledTextStyle(isLeftAligned = leftAlign)
        }

        val scale = min(1f, MAX_SAMPLE_DIM.toFloat() / max(srcW, srcH).toFloat())
        val w = max(8, (srcW * scale).toInt())
        val h = max(8, (srcH * scale).toInt())

        val pixels = IntArray(w * h)
        if (scale >= 0.999f) {
            bitmap.getPixels(pixels, 0, w, x0, y0, w, h)
        } else {
            val crop = Bitmap.createBitmap(bitmap, x0, y0, srcW, srcH)
            val scaled = Bitmap.createScaledBitmap(crop, w, h, true)
            scaled.getPixels(pixels, 0, w, 0, 0, w, h)
            if (scaled !== crop) scaled.recycle()
            crop.recycle()
        }

        return classifyPixels(pixels, w, h, leftAlign)
    }

    /**
     * Pure pixel-array classifier (JVM unit-testable without Android Bitmap scaling).
     */
    internal fun classifyPixels(
        pixels: IntArray,
        width: Int,
        height: Int,
        isLeftAligned: Boolean = false
    ): SampledTextStyle {
        if (width < 6 || height < 6 || pixels.size < width * height) {
            return SampledTextStyle(isLeftAligned = isLeftAligned)
        }
        val n = width * height
        val dark = BooleanArray(n)
        val white = BooleanArray(n)

        for (i in 0 until n) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val cMax = max(r, max(g, b))
            val cMin = min(r, min(g, b))
            val sat = cMax - cMin
            val luma = (0.299f * r + 0.587f * g + 0.114f * b)
            if (luma < 95f && sat < 60) {
                dark[i] = true
            } else if (luma > 195f && sat < 60) {
                white[i] = true
            }
        }

        val darkGlyphs = countSurroundedGlyphs(dark, white, width, height)
        val whiteGlyphs = countSurroundedGlyphs(white, dark, width, height)

        return when {
            darkGlyphs >= 3 && darkGlyphs.toFloat() >= whiteGlyphs * 1.25f -> {
                SampledTextStyle(
                    textColor = Color.BLACK,
                    outlineColor = Color.WHITE,
                    isLeftAligned = isLeftAligned
                )
            }
            whiteGlyphs >= 3 && whiteGlyphs.toFloat() >= darkGlyphs * 1.25f -> {
                SampledTextStyle(
                    textColor = Color.WHITE,
                    outlineColor = Color.BLACK,
                    isLeftAligned = isLeftAligned
                )
            }
            else -> SampledTextStyle(isLeftAligned = isLeftAligned)
        }
    }

    internal fun detectLeftAlignedLabel(originalText: String): Boolean {
        val trimmed = originalText.trim()
        if (trimmed.isEmpty()) return false
        val lines = trimmed.split('\n').map { it.trim() }.filter { it.isNotEmpty() }
        if (lines.any { LABEL_PREFIX_REGEX.containsMatchIn(it) }) {
            return true
        }
        return false
    }

    private fun countSurroundedGlyphs(
        coreMask: BooleanArray,
        oppMask: BooleanArray,
        width: Int,
        height: Int
    ): Int {
        val visited = BooleanArray(width * height)
        val queue = IntArray(width * height)
        val maxGlyphW = max(8, (width * 0.25f).toInt())
        val maxGlyphH = max(8, (height * 0.70f).toInt())
        var glyphCount = 0

        for (startIdx in 0 until width * height) {
            if (!coreMask[startIdx] || visited[startIdx]) continue

            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var minX = startIdx % width
            var maxX = minX
            var minY = startIdx / width
            var maxY = minY
            var area = 0

            while (head < tail) {
                val idx = queue[head++]
                area++
                val x = idx % width
                val y = idx / width
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y

                if (x > 0) {
                    val left = idx - 1
                    if (coreMask[left] && !visited[left]) {
                        visited[left] = true
                        queue[tail++] = left
                    }
                }
                if (x + 1 < width) {
                    val right = idx + 1
                    if (coreMask[right] && !visited[right]) {
                        visited[right] = true
                        queue[tail++] = right
                    }
                }
                if (y > 0) {
                    val up = idx - width
                    if (coreMask[up] && !visited[up]) {
                        visited[up] = true
                        queue[tail++] = up
                    }
                }
                if (y + 1 < height) {
                    val down = idx + width
                    if (coreMask[down] && !visited[down]) {
                        visited[down] = true
                        queue[tail++] = down
                    }
                }
            }

            val cw = maxX - minX + 1
            val ch = maxY - minY + 1
            if (area < 8 || ch < 5 || cw < 2 || cw > maxGlyphW || ch > maxGlyphH) {
                continue
            }

            val pad = 2
            val topOk = hasAnyInRect(
                oppMask, width, height,
                minX - 1, minY - pad, maxX + 1, minY - 1
            )
            val botOk = hasAnyInRect(
                oppMask, width, height,
                minX - 1, maxY + 1, maxX + 1, maxY + pad
            )
            val leftOk = hasAnyInRect(
                oppMask, width, height,
                minX - pad, minY - 1, minX - 1, maxY + 1
            )
            val rightOk = hasAnyInRect(
                oppMask, width, height,
                maxX + 1, minY - 1, maxX + pad, maxY + 1
            )
            val sides = (if (topOk) 1 else 0) +
                (if (botOk) 1 else 0) +
                (if (leftOk) 1 else 0) +
                (if (rightOk) 1 else 0)
            if (sides >= 3) {
                glyphCount++
            }
        }
        return glyphCount
    }

    private fun hasAnyInRect(
        mask: BooleanArray,
        width: Int,
        height: Int,
        x0: Int,
        y0: Int,
        x1: Int,
        y1: Int
    ): Boolean {
        val sx0 = x0.coerceIn(0, width - 1)
        val sy0 = y0.coerceIn(0, height - 1)
        val sx1 = x1.coerceIn(0, width - 1)
        val sy1 = y1.coerceIn(0, height - 1)
        if (sx0 > sx1 || sy0 > sy1) return false
        for (y in sy0..sy1) {
            val rowOff = y * width
            for (x in sx0..sx1) {
                if (mask[rowOff + x]) return true
            }
        }
        return false
    }
}
