package com.example.service

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pure Kotlin image-processing helpers for [AotInpainterEngine], separated for
 * deterministic JVM/Robolectric unit testing without requiring native ONNX .so libs.
 */
internal object AotInpaintSupport {

    data class CropPlan(
        val srcRect: Rect,
        val padRight: Int,
        val padBottom: Int,
        val modelWidth: Int,
        val modelHeight: Int,
        val scale: Float
    )

    /**
     * Merges nearby free-text rectangles (e.g. 3 stacked caption lines) into
     * compact clusters so AOT runs once per text block instead of per line.
     */
    fun clusterRegions(
        regions: List<Rect>,
        imageWidth: Int,
        imageHeight: Int,
        mergeGapX: Int = 36,
        mergeGapY: Int = 24
    ): List<Rect> {
        val valid = regions.mapNotNull { r ->
            val clamped = Rect(
                r.left.coerceIn(0, imageWidth),
                r.top.coerceIn(0, imageHeight),
                r.right.coerceIn(0, imageWidth),
                r.bottom.coerceIn(0, imageHeight)
            )
            if (clamped.width() >= 4 && clamped.height() >= 4) clamped else null
        }.toMutableList()
        if (valid.size <= 1) return valid

        var merged = true
        while (merged) {
            merged = false
            outer@ for (i in 0 until valid.size) {
                for (j in i + 1 until valid.size) {
                    val a = valid[i]
                    val b = valid[j]
                    val nearX = a.left - mergeGapX <= b.right && b.left - mergeGapX <= a.right
                    val nearY = a.top - mergeGapY <= b.bottom && b.top - mergeGapY <= a.bottom
                    if (nearX && nearY) {
                        val uL = min(a.left, b.left)
                        val uT = min(a.top, b.top)
                        val uR = max(a.right, b.right)
                        val uB = max(a.bottom, b.bottom)
                        if ((uR - uL) <= 1024 && (uB - uT) <= 1024) {
                            valid[i] = Rect(uL, uT, uR, uB)
                            valid.removeAt(j)
                            merged = true
                            break@outer
                        }
                    }
                }
            }
        }
        return valid
    }

    /**
     * Computes a context-padded crop whose model input dimensions are multiples of 8
     * (required by AOTGenerator's 2× stride-2 encoder/decoder) and bounded by [maxSide].
     */
    fun planCrop(
        cluster: Rect,
        imageWidth: Int,
        imageHeight: Int,
        contextPad: Int = 40,
        maxSide: Int = 384
    ): CropPlan? {
        if (imageWidth < 8 || imageHeight < 8 || cluster.isEmpty) return null
        val x1 = (cluster.left - contextPad).coerceAtLeast(0)
        val y1 = (cluster.top - contextPad).coerceAtLeast(0)
        val x2 = (cluster.right + contextPad).coerceAtMost(imageWidth)
        val y2 = (cluster.bottom + contextPad).coerceAtMost(imageHeight)
        val srcW = x2 - x1
        val srcH = y2 - y1
        if (srcW < 8 || srcH < 8) return null

        val maxDim = max(srcW, srcH)
        val scale = if (maxDim > maxSide) maxSide.toFloat() / maxDim.toFloat() else 1.0f
        val scaledW = max(8, (srcW * scale).roundToInt())
        val scaledH = max(8, (srcH * scale).roundToInt())
        val modelW = ((scaledW + 7) / 8) * 8
        val modelH = ((scaledH + 7) / 8) * 8
        return CropPlan(
            srcRect = Rect(x1, y1, x2, y2),
            padRight = modelW - scaledW,
            padBottom = modelH - scaledH,
            modelWidth = modelW,
            modelHeight = modelH,
            scale = scale
        )
    }

    /**
     * Builds a tight text-stroke + outline-halo binary mask (`true` = erase, `false` = keep)
     * strictly inside [regionsInCrop]. Handles both white-text-with-dark-outline (most anime/manga
     * floating text) and dark-text-with-light-outline.
     *
     * Non-text artwork pixels outside [regionsInCrop] are always `false` (100% preserved).
     */
    fun buildStrokeMask(
        pixels: IntArray,
        width: Int,
        height: Int,
        regionsInCrop: List<Rect>
    ): BooleanArray {
        val total = width * height
        val roi = BooleanArray(total)
        val roiPad = 6
        for (r in regionsInCrop) {
            val l = (r.left - roiPad).coerceIn(0, width - 1)
            val t = (r.top - roiPad).coerceIn(0, height - 1)
            val ri = (r.right + roiPad).coerceIn(0, width)
            val b = (r.bottom + roiPad).coerceIn(0, height)
            for (y in t until b) {
                val row = y * width
                for (x in l until ri) {
                    roi[row + x] = true
                }
            }
        }

        val luma = IntArray(total)
        val chroma = IntArray(total)
        for (i in 0 until total) {
            val px = pixels[i]
            val r = (px ushr 16) and 0xFF
            val g = (px ushr 8) and 0xFF
            val b = px and 0xFF
            luma[i] = (r * 77 + g * 150 + b * 29) ushr 8
            chroma[i] = max(r, max(g, b)) - min(r, min(g, b))
        }

        // Detect bright low-chroma text cores (white/near-white outlined text)
        val whiteCore = BooleanArray(total)
        var whiteCoreCount = 0
        // Detect very dark low-chroma text cores (black text on light artwork)
        val darkCore = BooleanArray(total)
        var darkCoreCount = 0
        var lightBgCount = 0
        var coloredInkCount = 0
        var roiCount = 0

        for (i in 0 until total) {
            if (!roi[i]) continue
            roiCount++
            val lum = luma[i]
            val chr = chroma[i]
            if (lum >= 165 && chr <= 42) lightBgCount++
            if (lum >= 200 && chr <= 55) {
                whiteCore[i] = true
                whiteCoreCount++
            } else if (lum <= 58 && chr <= 48) {
                darkCore[i] = true
                darkCoreCount++
            } else if (chr >= 45 && lum < 228) {
                coloredInkCount++
            }
        }

        // Bold black-core + thick white-halo free-text path (e.g. "THE ANSWER IS: THE SEA!!",
        // "KOZUE-CHAN...", "HOLD BACK ANYMORE..."):
        // Mask BOTH the black letter cores touching the white halo AND the full thick white
        // outline halo (up to 12px from black cores) so zero black ink pixels remain on the
        // mask boundary to cause black smudge blobs in AOT-GAN, while solid black hair/ribbons
        // or panel borders not adjacent to the white halo stay protected.
        if (roiCount > 0 && darkCoreCount >= 24 && whiteCoreCount >= 24) {
            val pureWhitePx = BooleanArray(total) { i ->
                roi[i] && luma[i] >= 232 && chroma[i] <= 32
            }
            val nearPureWhite = dilateSquare(pureWhitePx, width, height, radius = 6)
            val outlinedBlackCore = BooleanArray(total)
            var outlinedBlackCount = 0
            for (i in 0 until total) {
                if (roi[i] && luma[i] <= 52 && chroma[i] <= 45 && nearPureWhite[i]) {
                    outlinedBlackCore[i] = true
                    outlinedBlackCount++
                }
            }
            if (outlinedBlackCount >= max(24, (roiCount * 0.06f).toInt())) {
                val nearOutlinedBlack = dilateSquare(outlinedBlackCore, width, height, radius = 12)
                val combined = BooleanArray(total)
                var haloCount = 0
                for (i in 0 until total) {
                    val isHalo = roi[i] && luma[i] >= 225 && chroma[i] <= 38 && nearOutlinedBlack[i]
                    if (isHalo) haloCount++
                    if (outlinedBlackCore[i] || isHalo) {
                        combined[i] = true
                    }
                }
                if (haloCount >= max(24, (roiCount * 0.05f).toInt())) {
                    val closed = erodeSquare(
                        dilateSquare(combined, width, height, radius = 3),
                        width,
                        height,
                        radius = 1
                    )
                    return dilateSquare(closed, width, height, radius = 3)
                }
            }
        }

        // Colored-ink text on bright/white background (e.g. pink/magenta/red/blue manga lettering):
        // When the ROI is mostly bright low-chroma background and contains saturated colored strokes
        // with almost no dark ink, mask the colored ink strokes (+ 4px anti-aliased fringe).
        if (roiCount > 0 && lightBgCount > (roiCount * 0.40f).toInt() && coloredInkCount >= 16 && coloredInkCount > darkCoreCount * 2) {
            val coloredInk = BooleanArray(total)
            var cCount = 0
            for (i in 0 until total) {
                if (!roi[i]) continue
                if (chroma[i] >= 36 && luma[i] < 232) {
                    coloredInk[i] = true
                    cCount++
                }
            }
            if (cCount >= 16) {
                return dilateSquare(coloredInk, width, height, radius = 4)
            }
        }

        // Light / pastel translucent bubble path (dark letters on bright/pastel background):
        // Avoid misclassifying the entire bright pastel bubble as whiteCore! Instead mask ONLY
        // thin dark letter strokes (+ 5px white-outline halo), explicitly protecting thick dark
        // hair/panel blocks and saturated colored (purple/blue) bubble borders.
        if (roiCount > 0 && lightBgCount > (roiCount * 0.45f).toInt() && darkCoreCount >= 8) {
            val veryDark = BooleanArray(total) { i -> luma[i] < 115 && chroma[i] < 45 }
            val thickDark = erodeSquare(veryDark, width, height, radius = 3)
            val thickDarkGuard = dilateSquare(thickDark, width, height, radius = 4)

            val letterInk = BooleanArray(total)
            var inkCount = 0
            for (i in 0 until total) {
                if (!roi[i]) continue
                val coloredBorder = chroma[i] > 42 && luma[i] < 155
                if (luma[i] < 160 && chroma[i] < 38 && !thickDarkGuard[i] && !coloredBorder) {
                    letterInk[i] = true
                    inkCount++
                }
            }
            if (inkCount >= 8) {
                val glyphDil = dilateSquare(letterInk, width, height, radius = 5)
                val letterCore = dilateSquare(letterInk, width, height, radius = 2)
                return BooleanArray(total) { i ->
                    (glyphDil[i] && !thickDarkGuard[i]) || letterCore[i]
                }
            }
        }

        val mask = BooleanArray(total)
        var maskCount = 0

        // 1. White-core + immediate dark-outline halo (e.g. anime captions/SFX)
        if (whiteCoreCount >= 12) {
            val whiteHalo = dilateSquare(whiteCore, width, height, radius = 3)
            for (i in 0 until total) {
                if (whiteCore[i] || (whiteHalo[i] && luma[i] <= 125)) {
                    mask[i] = true
                    maskCount++
                }
            }
        }

        // 2. Dark-core + immediate bright-outline halo (when dark text dominates ROI)
        if (darkCoreCount >= 12 && (whiteCoreCount < 12 || darkCoreCount > whiteCoreCount * 2)) {
            val darkHalo = dilateSquare(darkCore, width, height, radius = 2)
            for (i in 0 until total) {
                if (darkCore[i] || (darkHalo[i] && luma[i] >= 185 && chroma[i] <= 55)) {
                    if (!mask[i]) {
                        mask[i] = true
                        maskCount++
                    }
                }
            }
        }

        // 3. Fallback: if text had unusual color/low contrast, mask the tight inner ROI
        if (roiCount > 0 && maskCount < max(16, (roiCount * 0.04f).toInt())) {
            for (r in regionsInCrop) {
                val l = r.left.coerceIn(0, width - 1)
                val t = r.top.coerceIn(0, height - 1)
                val ri = r.right.coerceIn(0, width)
                val b = r.bottom.coerceIn(0, height)
                for (y in t until b) {
                    val row = y * width
                    for (x in l until ri) {
                        mask[row + x] = true
                    }
                }
            }
        }

        // Close tiny interior letter holes (O, A, R, P, D) and dilate by 3px so zero
        // anti-aliased outline pixels remain on the mask boundary to leak back into AOT.
        val closed = erodeSquare(dilateSquare(mask, width, height, radius = 2), width, height, radius = 1)
        return dilateSquare(closed, width, height, radius = 2)
    }

    internal fun dilateSquare(src: BooleanArray, width: Int, height: Int, radius: Int): BooleanArray {
        if (radius <= 0) return src.copyOf()
        val horiz = BooleanArray(width * height)
        for (y in 0 until height) {
            val row = y * width
            var count = 0
            for (x in 0 until min(width, radius + 1)) {
                if (src[row + x]) count++
            }
            for (x in 0 until width) {
                horiz[row + x] = count > 0
                val rem = x - radius
                if (rem >= 0 && src[row + rem]) count--
                val add = x + radius + 1
                if (add < width && src[row + add]) count++
            }
        }
        // Row-major vertical pass using column counters for L1-cache-friendly sequential access
        val out = BooleanArray(width * height)
        val colCount = IntArray(width)
        val initLimit = min(height, radius + 1)
        for (y in 0 until initLimit) {
            val rowOff = y * width
            for (x in 0 until width) if (horiz[rowOff + x]) colCount[x]++
        }
        for (y in 0 until height) {
            val outOff = y * width
            for (x in 0 until width) out[outOff + x] = colCount[x] > 0
            val rem = y - radius
            if (rem >= 0) {
                val remOff = rem * width
                for (x in 0 until width) if (horiz[remOff + x]) colCount[x]--
            }
            val add = y + radius + 1
            if (add < height) {
                val addOff = add * width
                for (x in 0 until width) if (horiz[addOff + x]) colCount[x]++
            }
        }
        return out
    }

    internal fun erodeSquare(src: BooleanArray, width: Int, height: Int, radius: Int): BooleanArray {
        if (radius <= 0) return src.copyOf()
        val inv = BooleanArray(src.size) { !src[it] }
        val dilatedInv = dilateSquare(inv, width, height, radius)
        return BooleanArray(src.size) { !dilatedInv[it] }
    }

    /**
     * Computes a soft 3×3-feathered alpha mask (`0f..1f`) from a binary mask for seamless
     * compositing of inpainted pixels back onto the untouched original artwork.
     */
    fun featherMask(mask: BooleanArray, width: Int, height: Int): FloatArray {
        val out = FloatArray(width * height)
        for (y in 0 until height) {
            val y0 = max(0, y - 1)
            val y1 = min(height - 1, y + 1)
            for (x in 0 until width) {
                val x0 = max(0, x - 1)
                val x1 = min(width - 1, x + 1)
                var sum = 0
                var n = 0
                for (ny in y0..y1) {
                    val row = ny * width
                    for (nx in x0..x1) {
                        if (mask[row + nx]) sum++
                        n++
                    }
                }
                out[y * width + x] = if (n > 0) sum.toFloat() / n.toFloat() else 0f
            }
        }
        return out
    }

    /**
     * Reflect-pads a coordinate into `[0, limit - 1]` for seamless edge padding.
     */
    fun reflectIndex(i: Int, limit: Int): Int {
        if (limit <= 1) return 0
        var v = i
        while (v < 0 || v >= limit) {
            v = if (v < 0) -v else 2 * limit - 2 - v
        }
        return v
    }

    /**
     * Packs RGB pixels and binary mask into AOTGenerator's exact ONNX input buffers:
     * - `image`: `[1, 3, modelH, modelW]` in `[-1, 1]` with masked pixels zeroed (`img * (1 - mask)`)
     * - `mask`: `[1, 1, modelH, modelW]` in `{0f, 1f}` (`1f` = hole to fill)
     */
    fun packInputs(
        pixels: IntArray,
        mask: BooleanArray,
        srcW: Int,
        srcH: Int,
        modelW: Int,
        modelH: Int
    ): Pair<FloatArray, FloatArray> {
        val plane = modelW * modelH
        val imgBuf = FloatArray(3 * plane)
        val mskBuf = FloatArray(plane)
        for (y in 0 until modelH) {
            val sy = reflectIndex(y, srcH)
            val inSrcY = y < srcH
            val dstRow = y * modelW
            val srcRow = sy * srcW
            for (x in 0 until modelW) {
                val sx = reflectIndex(x, srcW)
                val inSrc = inSrcY && x < srcW
                val m = if (inSrc && mask[srcRow + sx]) 1f else 0f
                val dstIdx = dstRow + x
                mskBuf[dstIdx] = m
                if (m > 0.5f) {
                    imgBuf[dstIdx] = 0f
                    imgBuf[plane + dstIdx] = 0f
                    imgBuf[2 * plane + dstIdx] = 0f
                } else {
                    val px = pixels[srcRow + sx]
                    val r = ((px ushr 16) and 0xFF) / 127.5f - 1f
                    val g = ((px ushr 8) and 0xFF) / 127.5f - 1f
                    val b = (px and 0xFF) / 127.5f - 1f
                    imgBuf[dstIdx] = r
                    imgBuf[plane + dstIdx] = g
                    imgBuf[2 * plane + dstIdx] = b
                }
            }
        }
        return imgBuf to mskBuf
    }

    /**
     * Unpacks AOTGenerator's `[-1, 1]` `[1, 3, modelH, modelW]` output tensor into ARGB pixels
     * for the unpadded `[srcW × srcH]` region.
     */
    fun unpackOutput(
        output: FloatArray,
        srcW: Int,
        srcH: Int,
        modelW: Int,
        modelH: Int
    ): IntArray {
        val plane = modelW * modelH
        val out = IntArray(srcW * srcH)
        for (y in 0 until srcH) {
            val srcRow = y * modelW
            val dstRow = y * srcW
            for (x in 0 until srcW) {
                val idx = srcRow + x
                val r = ((output[idx].coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt().coerceIn(0, 255)
                val g = ((output[plane + idx].coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt().coerceIn(0, 255)
                val b = ((output[2 * plane + idx].coerceIn(-1f, 1f) + 1f) * 127.5f).roundToInt().coerceIn(0, 255)
                out[dstRow + x] = Color.rgb(r, g, b)
            }
        }
        return out
    }
}

/**
 * Manga/comic-specific lightweight ONNX inpainter backed by `assets/models/aot_manga.onnx`
 * (AOTGenerator, ~21.7 MB, MIT/manga-image-translator architecture).
 *
 * Designed specifically for **non-bubble free-text (`text_free`)** regions over detailed
 * artwork so regular speech bubbles remain 0ms contour-masked while floating text is cleanly
 * erased without blurring or photo-GAN hallucinations.
 */
class AotInpainterEngine(context: Context) {

    private val appContext = context.applicationContext
    private val initLock = Any()
    private val runLock = Any()

    @Volatile
    private var ortEnv: OrtEnvironment? = null

    @Volatile
    private var session: OrtSession? = null

    @Volatile
    private var initFailed = false

    @Volatile
    private var isClosed = false

    fun isAvailable(): Boolean = !isClosed && !initFailed && (session != null || ensureInitialized())

    private fun ensureInitialized(): Boolean {
        if (isClosed || initFailed) return false
        if (session != null) return true
        synchronized(initLock) {
            if (isClosed || initFailed) return false
            if (session != null) return true
            return try {
                val modelFile = copyModelToCache() ?: run {
                    initFailed = true
                    return false
                }
                val env = OrtEnvironment.getEnvironment()
                val created = OnnxSessionFactory.createSession(
                    env = env,
                    modelFile = modelFile,
                    context = appContext,
                    cacheKey = "aot_manga",
                    enableMemoryPattern = false
                )
                ortEnv = env
                session = created
                Log.i(TAG, "AOT manga inpainter initialized (${modelFile.length() / 1024} KB)")
                true
            } catch (t: Throwable) {
                Log.w(TAG, "AOT manga inpainter unavailable: ${t.message}")
                initFailed = true
                false
            }
        }
    }

    private fun copyModelToCache(): File? {
        return try {
            val outDir = File(appContext.cacheDir, "onnx_models")
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = File(outDir, MODEL_FILE_NAME)
            val expectedSize = try {
                appContext.assets.openFd(MODEL_ASSET_PATH).use { it.length }
            } catch (_: Throwable) {
                EXPECTED_MODEL_BYTES
            }
            if (outFile.exists() && outFile.length() > 1_000_000L &&
                (expectedSize <= 0L || outFile.length() == expectedSize)
            ) {
                return outFile
            }
            val tmpFile = File(outDir, "$MODEL_FILE_NAME.tmp")
            appContext.assets.open(MODEL_ASSET_PATH).use { input ->
                FileOutputStream(tmpFile).use { output ->
                    input.copyTo(output, bufferSize = 64 * 1024)
                }
            }
            if (outFile.exists()) outFile.delete()
            if (!tmpFile.renameTo(outFile)) {
                tmpFile.copyTo(outFile, overwrite = true)
                tmpFile.delete()
            }
            outFile
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to extract $MODEL_ASSET_PATH: ${t.message}")
            null
        }
    }

    /**
     * Inpaints [regions] in-place onto [targetBitmap] (must be mutable ARGB_8888).
     * Returns the list of region rects that were successfully inpainted.
     * On any error or OOM, leaves [targetBitmap] safely intact and returns emptyList().
     */
    fun inpaintInPlace(
        targetBitmap: Bitmap,
        regions: List<Rect>,
        protectedRects: List<Rect> = emptyList()
    ): List<Rect> {
        if (regions.isEmpty() || targetBitmap.isRecycled || !targetBitmap.isMutable) return emptyList()
        if (!ensureInitialized()) return emptyList()

        val imgW = targetBitmap.width
        val imgH = targetBitmap.height
        val clusters = AotInpaintSupport.clusterRegions(regions, imgW, imgH)
        if (clusters.isEmpty()) return emptyList()

        val inpainted = mutableListOf<Rect>()
        synchronized(runLock) {
            if (isClosed) return emptyList()
            val env = ortEnv ?: return emptyList()
            val ortSession = session ?: return emptyList()
            for (cluster in clusters) {
                val plan = AotInpaintSupport.planCrop(cluster, imgW, imgH) ?: continue
                val subRegions = regions.mapNotNull { r ->
                    if (!Rect.intersects(r, cluster)) return@mapNotNull null
                    val inter = Rect()
                    if (inter.setIntersect(r, plan.srcRect)) {
                        Rect(
                            inter.left - plan.srcRect.left,
                            inter.top - plan.srcRect.top,
                            inter.right - plan.srcRect.left,
                            inter.bottom - plan.srcRect.top
                        )
                    } else null
                }
                if (subRegions.isEmpty()) continue
                try {
                    if (runSingleCluster(env, ortSession, targetBitmap, plan, subRegions, protectedRects)) {
                        inpainted.add(Rect(cluster))
                    }
                } catch (oom: OutOfMemoryError) {
                    Log.w(TAG, "OOM during AOT inpaint on $cluster; skipping remaining clusters")
                    break
                } catch (t: Throwable) {
                    Log.w(TAG, "AOT inpaint failed for $cluster: ${t.message}")
                }
            }
        }
        return inpainted
    }

    private fun runSingleCluster(
        env: OrtEnvironment,
        ortSession: OrtSession,
        targetBitmap: Bitmap,
        plan: AotInpaintSupport.CropPlan,
        subRegionsSrc: List<Rect>,
        protectedRects: List<Rect>
    ): Boolean {
        val srcW = plan.srcRect.width()
        val srcH = plan.srcRect.height()
        val origCrop = Bitmap.createBitmap(targetBitmap, plan.srcRect.left, plan.srcRect.top, srcW, srcH)
        var scaledCrop: Bitmap? = null
        var predBitmap: Bitmap? = null
        var upscaledPred: Bitmap? = null
        var imgTensor: OnnxTensor? = null
        var maskTensor: OnnxTensor? = null
        var ortResult: OrtSession.Result? = null
        try {
            val workW: Int
            val workH: Int
            val workBmp: Bitmap
            val workRegions: List<Rect>
            if (plan.scale < 0.999f) {
                workW = plan.modelWidth - plan.padRight
                workH = plan.modelHeight - plan.padBottom
                scaledCrop = Bitmap.createScaledBitmap(origCrop, workW, workH, true)
                workBmp = scaledCrop
                workRegions = subRegionsSrc.map { r ->
                    Rect(
                        (r.left * plan.scale).roundToInt().coerceIn(0, workW - 1),
                        (r.top * plan.scale).roundToInt().coerceIn(0, workH - 1),
                        (r.right * plan.scale).roundToInt().coerceIn(1, workW),
                        (r.bottom * plan.scale).roundToInt().coerceIn(1, workH)
                    )
                }
            } else {
                workW = srcW
                workH = srcH
                workBmp = origCrop
                workRegions = subRegionsSrc
            }

            val workPixels = IntArray(workW * workH)
            workBmp.getPixels(workPixels, 0, workW, 0, 0, workW, workH)
            val workMask = AotInpaintSupport.buildStrokeMask(workPixels, workW, workH, workRegions)

            val (imgBuf, mskBuf) = AotInpaintSupport.packInputs(
                pixels = workPixels,
                mask = workMask,
                srcW = workW,
                srcH = workH,
                modelW = plan.modelWidth,
                modelH = plan.modelHeight
            )
            val imgDirect = ByteBuffer.allocateDirect(imgBuf.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(imgBuf); rewind()
            }
            val mskDirect = ByteBuffer.allocateDirect(mskBuf.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply {
                put(mskBuf); rewind()
            }
            imgTensor = OnnxTensor.createTensor(
                env,
                imgDirect,
                longArrayOf(1L, 3L, plan.modelHeight.toLong(), plan.modelWidth.toLong())
            )
            maskTensor = OnnxTensor.createTensor(
                env,
                mskDirect,
                longArrayOf(1L, 1L, plan.modelHeight.toLong(), plan.modelWidth.toLong())
            )
            ortResult = ortSession.run(mapOf("image" to imgTensor, "mask" to maskTensor))
            val outTensor = ortResult[0] as? OnnxTensor ?: return false
            val outFloatBuf = outTensor.floatBuffer ?: return false
            val expectedOutFloats = 3 * plan.modelWidth * plan.modelHeight
            if (outFloatBuf.remaining() < expectedOutFloats) return false
            val outArr = FloatArray(expectedOutFloats)
            outFloatBuf.get(outArr)

            val predPixelsWork = AotInpaintSupport.unpackOutput(
                output = outArr,
                srcW = workW,
                srcH = workH,
                modelW = plan.modelWidth,
                modelH = plan.modelHeight
            )

            // Composite ONLY masked pixels back onto the untouched original crop (in-place on origPixels)
            val origPixels = IntArray(srcW * srcH)
            origCrop.getPixels(origPixels, 0, srcW, 0, 0, srcW, srcH)

            val predPixelsSrc: IntArray
            val alphaSrc: FloatArray
            val workAlpha = AotInpaintSupport.featherMask(workMask, workW, workH)
            if (plan.scale < 0.999f) {
                predBitmap = Bitmap.createBitmap(predPixelsWork, workW, workH, Bitmap.Config.ARGB_8888)
                upscaledPred = Bitmap.createScaledBitmap(predBitmap, srcW, srcH, true)
                predPixelsSrc = IntArray(srcW * srcH)
                upscaledPred.getPixels(predPixelsSrc, 0, srcW, 0, 0, srcW, srcH)
                // Bilinear upscale of workAlpha guarantees 100% alignment with AOT's inference mask
                alphaSrc = FloatArray(srcW * srcH)
                val sxRatio = (workW - 1).coerceAtLeast(1).toFloat() / (srcW - 1).coerceAtLeast(1).toFloat()
                val syRatio = (workH - 1).coerceAtLeast(1).toFloat() / (srcH - 1).coerceAtLeast(1).toFloat()
                for (y in 0 until srcH) {
                    val fy = y * syRatio
                    val y0 = fy.toInt().coerceIn(0, workH - 1)
                    val y1 = (y0 + 1).coerceAtMost(workH - 1)
                    val wy = fy - y0
                    val dstRow = y * srcW
                    val row0 = y0 * workW
                    val row1 = y1 * workW
                    for (x in 0 until srcW) {
                        val fx = x * sxRatio
                        val x0 = fx.toInt().coerceIn(0, workW - 1)
                        val x1 = (x0 + 1).coerceAtMost(workW - 1)
                        val wx = fx - x0
                        val a0 = workAlpha[row0 + x0] * (1f - wx) + workAlpha[row0 + x1] * wx
                        val a1 = workAlpha[row1 + x0] * (1f - wx) + workAlpha[row1 + x1] * wx
                        alphaSrc[dstRow + x] = a0 * (1f - wy) + a1 * wy
                    }
                }
            } else {
                predPixelsSrc = predPixelsWork
                alphaSrc = workAlpha
            }

            // Never overwrite protected (e.g. failed/untranslated) text rects
            if (protectedRects.isNotEmpty()) {
                for (pr in protectedRects) {
                    val inter = Rect()
                    if (!inter.setIntersect(pr, plan.srcRect)) continue
                    val l = (inter.left - plan.srcRect.left).coerceIn(0, srcW - 1)
                    val t = (inter.top - plan.srcRect.top).coerceIn(0, srcH - 1)
                    val r = (inter.right - plan.srcRect.left).coerceIn(0, srcW)
                    val b = (inter.bottom - plan.srcRect.top).coerceIn(0, srcH)
                    for (y in t until b) {
                        val row = y * srcW
                        for (x in l until r) {
                            alphaSrc[row + x] = 0f
                        }
                    }
                }
            }

            for (i in origPixels.indices) {
                val a = alphaSrc[i]
                if (a >= 0.999f) {
                    origPixels[i] = predPixelsSrc[i]
                } else if (a > 0.001f) {
                    val o = origPixels[i]
                    val p = predPixelsSrc[i]
                    val inv = 1f - a
                    val r = (((p ushr 16) and 0xFF) * a + ((o ushr 16) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                    val g = (((p ushr 8) and 0xFF) * a + ((o ushr 8) and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                    val b = ((p and 0xFF) * a + (o and 0xFF) * inv).roundToInt().coerceIn(0, 255)
                    origPixels[i] = Color.rgb(r, g, b)
                }
            }
            targetBitmap.setPixels(
                origPixels,
                0,
                srcW,
                plan.srcRect.left,
                plan.srcRect.top,
                srcW,
                srcH
            )
            return true
        } finally {
            try { ortResult?.close() } catch (_: Throwable) {}
            try { imgTensor?.close() } catch (_: Throwable) {}
            try { maskTensor?.close() } catch (_: Throwable) {}
            if (upscaledPred != null && !upscaledPred.isRecycled) upscaledPred.recycle()
            if (predBitmap != null && !predBitmap.isRecycled) predBitmap.recycle()
            if (scaledCrop != null && !scaledCrop.isRecycled) scaledCrop.recycle()
            if (!origCrop.isRecycled) origCrop.recycle()
        }
    }

    fun releaseSession() {
        synchronized(initLock) {
            synchronized(runLock) {
                try { session?.close() } catch (_: Throwable) {}
                session = null
                ortEnv = null
            }
        }
    }

    fun close() {
        isClosed = true
        releaseSession()
    }

    companion object {
        private const val TAG = "AotInpainterEngine"
        private const val MODEL_FILE_NAME = "aot_manga.onnx"
        private const val MODEL_ASSET_PATH = "models/$MODEL_FILE_NAME"
        private const val EXPECTED_MODEL_BYTES = 22_738_494L
    }
}
