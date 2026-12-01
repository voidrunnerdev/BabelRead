package com.example.service

import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.util.Log
import java.io.File

/**
 * Centralized mobile-optimized ONNX Runtime session builder used across all on-device
 * AI engines (YOLO11s-seg, RT-DETR, PP-OCRv5 Det/Rec, AOT-GAN Inpainter).
 *
 * Applies:
 * - Graph fusion (`ALL_OPT`) with optional disk caching in `cacheDir/ort_opt` so subsequent
 *   launches skip repeated graph optimization passes.
 * - `SEQUENTIAL` execution mode + bounded `intraOpNumThreads` (2..4) for mobile big.LITTLE cores.
 * - `setMemoryPatternOptimization(true)` + `setCPUArenaAllocator(true)` to cut peak native RAM
 *   and eliminate per-inference native malloc/free churn.
 * - `session.intra_op.allow_spinning = 0` to prevent worker threads from busy-spinning and
 *   starving Jetpack Compose UI rendering or draining battery.
 */
object OnnxSessionFactory {

    private const val TAG = "BabelRead_ORT"
    private const val OPT_CACHE_DIR = "ort_opt_v1"

    fun recommendedIntraOpThreads(): Int =
        Runtime.getRuntime().availableProcessors().coerceIn(2, 4)

    fun createSessionOptions(
        context: Context? = null,
        cacheKey: String? = null,
        intraOpThreads: Int = recommendedIntraOpThreads(),
        enableMemoryPattern: Boolean = false
    ): OrtSession.SessionOptions {
        return OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            setIntraOpNumThreads(intraOpThreads.coerceIn(1, 6))
            setInterOpNumThreads(1)
            setMemoryPatternOptimization(enableMemoryPattern)
            setCPUArenaAllocator(true)
            runCatching {
                addConfigEntry("session.intra_op.allow_spinning", "0")
            }
            if (context != null && !cacheKey.isNullOrBlank()) {
                runCatching {
                    val dir = File(context.cacheDir, OPT_CACHE_DIR).apply { mkdirs() }
                    val optFile = File(dir, "$cacheKey.ort.onnx")
                    setOptimizedModelFilePath(optFile.absolutePath)
                }
            }
        }
    }

    /**
     * Loads a pre-optimized cached graph when available (matching source file size),
     * otherwise loads [modelFile] and persists the fused graph for faster future startups.
     */
    fun createSession(
        env: OrtEnvironment,
        modelFile: File,
        context: Context? = null,
        cacheKey: String? = null,
        intraOpThreads: Int = recommendedIntraOpThreads(),
        enableMemoryPattern: Boolean = false
    ): OrtSession {
        val resolvedKey = cacheKey?.takeIf { it.isNotBlank() }?.let { "${it}_${modelFile.length()}" }
        val cachedOptFile = if (context != null && resolvedKey != null) {
            File(File(context.cacheDir, OPT_CACHE_DIR), "$resolvedKey.ort.onnx")
        } else null

        if (cachedOptFile != null && cachedOptFile.exists() && cachedOptFile.length() > 1024L) {
            try {
                return createSessionOptions(
                    context = null,
                    cacheKey = null,
                    intraOpThreads = intraOpThreads,
                    enableMemoryPattern = enableMemoryPattern
                ).use { opts ->
                    env.createSession(cachedOptFile.absolutePath, opts)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Cached optimized ORT graph invalid for $resolvedKey, rebuilding: ${t.message}")
                runCatching { cachedOptFile.delete() }
            }
        }

        return createSessionOptions(
            context = context,
            cacheKey = resolvedKey,
            intraOpThreads = intraOpThreads,
            enableMemoryPattern = enableMemoryPattern
        ).use { opts ->
            env.createSession(modelFile.absolutePath, opts)
        }
    }
}
