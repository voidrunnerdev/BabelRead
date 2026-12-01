package com.example.util

import com.example.service.AotInpaintSupport
import com.example.service.NaturalOrderComparator
import com.example.service.PpOcrV5Engine
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.abs
import kotlin.math.min
import kotlin.random.Random

/**
 * Head-to-head equivalence + microbenchmark test comparing the OLD implementations
 * against the NEW optimized implementations in BabelRead.
 */
class OptimizationBenchmarkTest {

    // --- OLD reference implementations (verbatim from before optimization) ---

    private object OldNaturalOrderComparator : Comparator<String> {
        private val regex = Regex("(\\d+|\\D+)")
        override fun compare(s1: String, s2: String): Int {
            val tokens1 = regex.findAll(s1).map { it.value }.toList()
            val tokens2 = regex.findAll(s2).map { it.value }.toList()
            val minSize = minOf(tokens1.size, tokens2.size)
            for (i in 0 until minSize) {
                val t1 = tokens1[i]
                val t2 = tokens2[i]
                val isDigit1 = t1.all { it.isDigit() }
                val isDigit2 = t2.all { it.isDigit() }
                if (isDigit1 && isDigit2) {
                    val num1 = t1.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO
                    val num2 = t2.toBigIntegerOrNull() ?: java.math.BigInteger.ZERO
                    val cmp = num1.compareTo(num2)
                    if (cmp != 0) return cmp
                } else {
                    val cmp = t1.compareTo(t2, ignoreCase = true)
                    if (cmp != 0) return cmp
                }
            }
            return tokens1.size.compareTo(tokens2.size)
        }
    }

    private fun oldDilateSquare(src: BooleanArray, width: Int, height: Int, radius: Int): BooleanArray {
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
        val out = BooleanArray(width * height)
        for (x in 0 until width) {
            var count = 0
            for (y in 0 until min(height, radius + 1)) {
                if (horiz[y * width + x]) count++
            }
            for (y in 0 until height) {
                out[y * width + x] = count > 0
                val rem = y - radius
                if (rem >= 0 && horiz[rem * width + x]) count--
                val add = y + radius + 1
                if (add < height && horiz[add * width + x]) count++
            }
        }
        return out
    }

    private fun oldDecodeCtc(
        values: FloatBuffer,
        timesteps: Int,
        classCount: Int,
        dictionary: List<String>
    ): Pair<String, Float> {
        val tokens = ArrayList<String>()
        val confidences = ArrayList<Float>()
        var lastIndex = -1
        for (t in 0 until timesteps) {
            val base = t * classCount
            var bestIndex = 0
            var bestValue = values.get(base)
            for (c in 1 until classCount) {
                val value = values.get(base + c)
                if (value > bestValue) {
                    bestValue = value
                    bestIndex = c
                }
            }
            if (bestIndex != 0 && bestIndex != lastIndex) {
                val token = when {
                    bestIndex <= dictionary.size -> dictionary[bestIndex - 1]
                    bestIndex == dictionary.size + 1 -> " "
                    else -> null
                }
                if (token != null && (token != " " || tokens.isNotEmpty())) {
                    tokens.add(token)
                    confidences.add(bestValue)
                }
            }
            lastIndex = bestIndex
        }
        while (tokens.isNotEmpty() && tokens.last() == " ") {
            tokens.removeAt(tokens.lastIndex)
            confidences.removeAt(confidences.lastIndex)
        }
        if (tokens.isEmpty()) return "" to 0f
        val builder = StringBuilder(tokens.size)
        var confidenceSum = 0.0
        for (i in tokens.indices) {
            builder.append(tokens[i])
            confidenceSum += confidences[i]
        }
        val text = builder.toString().trim()
        val conf = if (text.isNotEmpty()) (confidenceSum / tokens.size).toFloat() else 0f
        return text to conf
    }

    @Test
    fun benchmarkNaturalOrderComparator() {
        val rng = Random(42)
        val names = List(2000) { idx ->
            val ch = (idx / 100) + 1
            val pg = (idx % 100) + 1
            val pad = if (pg % 3 == 0) "00$pg" else "$pg"
            "Chapter_${ch}_Page_${pad}.jpg"
        }.shuffled(rng)

        // Equivalence check
        val oldSorted = names.sortedWith(OldNaturalOrderComparator)
        val newSorted = names.sortedWith(NaturalOrderComparator)
        assertEquals("Sort output must be 100% identical!", oldSorted, newSorted)

        // Warmup
        repeat(3) {
            names.sortedWith(OldNaturalOrderComparator)
            names.sortedWith(NaturalOrderComparator)
        }

        val t0 = System.nanoTime()
        repeat(10) { names.sortedWith(OldNaturalOrderComparator) }
        val oldMs = (System.nanoTime() - t0) / 1e6 / 10.0

        val t1 = System.nanoTime()
        repeat(10) { names.sortedWith(NaturalOrderComparator) }
        val newMs = (System.nanoTime() - t1) / 1e6 / 10.0

        val speedup = oldMs / newMs.coerceAtLeast(0.001)
        println(String.format("BENCH_NATURAL_SORT | old=%.2f ms | new=%.2f ms | speedup=%.2fx | equivalence=100%%", oldMs, newMs, speedup))
        assertTrue("New comparator should be faster", newMs < oldMs)
    }

    @Test
    fun benchmarkDilateSquare() {
        val w = 384
        val h = 384
        val rng = Random(123)
        val src = BooleanArray(w * h) { rng.nextFloat() < 0.03f }

        // Equivalence check (bit-for-bit)
        val oldOut = oldDilateSquare(src, w, h, 8)
        val newOut = AotInpaintSupport.dilateSquare(src, w, h, 8)
        assertTrue("dilateSquare must be bit-for-bit identical!", oldOut.contentEquals(newOut))

        // Warmup
        repeat(20) {
            oldDilateSquare(src, w, h, 8)
            AotInpaintSupport.dilateSquare(src, w, h, 8)
        }

        val runs = 60
        val t0 = System.nanoTime()
        repeat(runs) { oldDilateSquare(src, w, h, 8) }
        val oldMs = (System.nanoTime() - t0) / 1e6 / runs

        val t1 = System.nanoTime()
        repeat(runs) { AotInpaintSupport.dilateSquare(src, w, h, 8) }
        val newMs = (System.nanoTime() - t1) / 1e6 / runs

        val speedup = oldMs / newMs.coerceAtLeast(0.001)
        println(String.format("BENCH_DILATE_384x384 | old=%.3f ms | new=%.3f ms | speedup=%.2fx | equivalence=100%%", oldMs, newMs, speedup))
    }

    @Test
    fun benchmarkDecodeCtcDirectBuffer() {
        val timesteps = 50
        val classCount = 12000 // Multilingual PP-OCRv5 vocab scale
        val dict = List(classCount - 2) { i -> ('A' + (i % 26)).toString() }
        val buf = ByteBuffer.allocateDirect(timesteps * classCount * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
        val rng = Random(7)
        val tmp = FloatArray(classCount)
        for (t in 0 until timesteps) {
            for (c in 0 until classCount) tmp[c] = rng.nextFloat() * 0.2f
            val peak = if (t % 3 == 0) 0 else (1 + (t * 7) % 26)
            tmp[peak] = 0.92f
            buf.position(t * classCount)
            buf.put(tmp)
        }
        buf.position(0)

        // Use reflection to invoke PpOcrV5Engine.decodeCtc without needing Android Context
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val f = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = f.get(null)
        val alloc = unsafeClass.getMethod("allocateInstance", Class::class.java)
        val engine = alloc.invoke(unsafe, PpOcrV5Engine::class.java) as PpOcrV5Engine

        val (oldText, oldConf) = oldDecodeCtc(buf, timesteps, classCount, dict)
        val newRes = engine.decodeCtc(buf, timesteps, classCount, dict)
        assertEquals("Decoded text must be 100% identical!", oldText, newRes.text)
        assertTrue("Decoded confidence must match!", abs(oldConf - newRes.confidence) < 1e-5f)

        // Warmup
        repeat(10) {
            oldDecodeCtc(buf, timesteps, classCount, dict)
            engine.decodeCtc(buf, timesteps, classCount, dict)
        }

        val runs = 40
        val t0 = System.nanoTime()
        repeat(runs) { oldDecodeCtc(buf, timesteps, classCount, dict) }
        val oldMs = (System.nanoTime() - t0) / 1e6 / runs

        val t1 = System.nanoTime()
        repeat(runs) { engine.decodeCtc(buf, timesteps, classCount, dict) }
        val newMs = (System.nanoTime() - t1) / 1e6 / runs

        val speedup = oldMs / newMs.coerceAtLeast(0.001)
        println(String.format("BENCH_DECODE_CTC_12K | old=%.3f ms | new=%.3f ms | speedup=%.2fx | equivalence=100%%", oldMs, newMs, speedup))
    }
}
