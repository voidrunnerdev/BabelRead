package com.example.service

import android.content.Context
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight, zero-dependency English manga OCR decoder & post-processor.
 *
 * Combines two fast layers (~0.3-0.5 ms/line on mobile CPU):
 * 1. CTC Prefix Beam Search re-scored with a 30k English word frequency lexicon
 *    so close runner-up probabilities (e.g. `6`/`G`, `0`/`O`, `L`/`U`, `I`/`l`)
 *    resolve to real English words directly from the model's softmax matrix.
 * 2. Weighted OCR visual-confusion & context-aware post-correction that repairs
 *    residual manga font artifacts (`60OD -> GOOD`, `LSING -> USING`,
 *    `UNBELEVABLE -> UNBELIEVABLE`, `50 GOOD -> SO GOOD`) while preserving real
 *    numbers (`100%`, `50 YEN`), ordinals (`3RD`), units (`50kg`), codes (`3D`, `A1`),
 *    and proper names (`Higuchi`, `Makino`, `Reikaen`, `Lilliana`).
 */
internal class EnglishOcrPostProcessor private constructor(
    private val assetLoader: (() -> Map<String, Int>)?,
    preloadedFreq: Map<String, Int>?
) {
    constructor(context: Context) : this(
        assetLoader = { loadDictionaryFromAssets(context.applicationContext) },
        preloadedFreq = null
    )

    internal constructor(wordFrequencies: Map<String, Int>) : this(
        assetLoader = null,
        preloadedFreq = wordFrequencies
    )

    companion object {
        private const val TAG = "BabelRead_EnOcrPost"
        private const val FREQ_DICT_ASSET = "models/en_ocr_freq_dict.txt"

        private const val BEAM_WIDTH = 6
        private const val TOP_K = 4
        private const val BLANK_FAST_PATH = 0.96f
        private const val MIN_TOKEN_PROB = 0.01f
        private const val NEG_INF = -1e30

        private const val MIN_LIGATURE_FREQ = 500
        private const val MIN_DIGIT_MIX_FREQ = 100
        private const val MIN_HIGH_CONFUSION_FREQ = 2_000
        private const val MIN_GENERAL_CONFUSION_FREQ = 5_000
        private const val MIN_INSERT_DELETE_FREQ = 2_000

        private val ORDINAL_REGEX = Regex("""^\d+(st|nd|rd|th)$""", RegexOption.IGNORE_CASE)
        private val NUMBER_WITH_UNIT_REGEX = Regex(
            """^\d+([.,]\d+)?(k|m|b|g|kg|mg|cm|mm|km|ml|l|s|ms|min|hr|hrs|am|pm|px|pt|gb|mb|kb|tb|hz|khz|mhz|ghz|fps|yen|usd|eur|hp|mp|xp|lv|lvl)$""",
            RegexOption.IGNORE_CASE
        )
        private val PURE_NUMBER_REGEX = Regex("""^[#$€£¥+-]?\d+([.,:/\-]\d+)*%?$""")
        private val SHORT_ALNUM_CODE_REGEX = Regex(
            """^(\d+[a-z]|[a-z]\d+|mp3|mp4|ps[1-5]|v\d+|x\d+|c4|3d|2d|4k|8k|hd|fhd)$""",
            RegexOption.IGNORE_CASE
        )

        private val LEADING_PUNCT = setOf('"', '\'', '(', '[', '{', '<', '“', '‘', '«', '¡', '¿', '-', '—', '–', '.', '…')
        private val TRAILING_PUNCT = setOf('"', '\'', ')', ']', '}', '>', '”', '’', '»', '!', '?', '.', ',', ':', ';', '-', '—', '–', '…', '~')

        private val MULTI_CHAR_LIGATURES: List<Pair<String, String>> = listOf(
            "rn" to "m",
            "cl" to "d",
            "vv" to "w",
            "ii" to "u",
            "ri" to "n",
            "nn" to "m",
            "li" to "h",
            "ln" to "h",
            "u" to "li",
            "m" to "rn"
        )

        private val DIGIT_TO_LETTERS: Map<Char, CharArray> = mapOf(
            '0' to charArrayOf('o', 'd'),
            '1' to charArrayOf('i', 'l'),
            '5' to charArrayOf('s'),
            '6' to charArrayOf('g', 'b'),
            '8' to charArrayOf('b'),
            '2' to charArrayOf('z'),
            '3' to charArrayOf('e'),
            '4' to charArrayOf('a'),
            '7' to charArrayOf('t'),
            '9' to charArrayOf('g', 'q')
        )

        // Pair(replacementChar, isHighPriorityConfusion)
        private val VISUAL_CONFUSIONS: Map<Char, List<Pair<Char, Boolean>>> = mapOf(
            'l' to listOf('u' to true, 'i' to true, 't' to false, 'j' to false),
            'i' to listOf('l' to true, 't' to false, 'j' to false, 'r' to false),
            'u' to listOf('v' to true, 'l' to true, 'n' to false, 'o' to false),
            'v' to listOf('u' to true, 'y' to true, 'w' to false),
            'y' to listOf('v' to true, 't' to false),
            'o' to listOf('d' to true, 'c' to true, 'q' to false, 'e' to false, 'a' to false),
            'd' to listOf('o' to true, 'b' to false, 'p' to false, 'a' to false),
            'c' to listOf('g' to true, 'o' to true, 'e' to false),
            'g' to listOf('c' to true, 'q' to false, 's' to false, 'o' to false),
            'e' to listOf('f' to true, 'c' to false, 'o' to false, 'a' to false),
            'f' to listOf('e' to true, 't' to false, 'p' to false),
            'b' to listOf('r' to true, 'p' to false, 'd' to false, 'h' to false),
            'r' to listOf('b' to true, 'p' to false, 'n' to false, 'k' to false, 't' to false),
            'p' to listOf('r' to false, 'b' to false, 'f' to false),
            'm' to listOf('n' to true, 'h' to false, 'w' to false),
            'n' to listOf('m' to true, 'h' to false, 'r' to false, 'u' to false),
            'h' to listOf('n' to false, 'b' to false, 'k' to false, 'm' to false),
            'k' to listOf('r' to false, 'h' to false, 'x' to false),
            't' to listOf('f' to false, 'i' to false, 'l' to false, 'r' to false),
            's' to listOf('g' to false, 'e' to false, 'c' to false),
            'a' to listOf('o' to false, 'd' to false, 'e' to false, 'r' to false),
            'w' to listOf('v' to false, 'm' to false),
            'q' to listOf('o' to false, 'g' to false),
            'j' to listOf('i' to false, 'l' to false),
            'z' to listOf('s' to false, 'x' to false)
        )

        private val THIN_INSERT_CHARS = charArrayOf('i', 'l', 't', 'e', 'r', 'a', 'o', 's', 'n', 'u', 'h')

        private val EXTRA_COMMON_WORDS: Map<String, Int> = mapOf(
            "don't" to 50_000, "it's" to 80_000, "can't" to 45_000, "won't" to 35_000,
            "i'm" to 90_000, "you're" to 60_000, "we're" to 40_000, "they're" to 40_000,
            "isn't" to 35_000, "aren't" to 25_000, "wasn't" to 30_000, "weren't" to 20_000,
            "didn't" to 45_000, "doesn't" to 40_000, "haven't" to 25_000, "hasn't" to 20_000,
            "hadn't" to 15_000, "wouldn't" to 25_000, "couldn't" to 25_000, "shouldn't" to 20_000,
            "that's" to 60_000, "what's" to 45_000, "there's" to 35_000, "here's" to 25_000,
            "who's" to 20_000, "let's" to 45_000, "he's" to 40_000, "she's" to 40_000,
            "i'll" to 50_000, "you'll" to 35_000, "we'll" to 30_000, "they'll" to 25_000,
            "i've" to 45_000, "you've" to 30_000, "we've" to 25_000, "they've" to 20_000,
            "i'd" to 35_000, "you'd" to 25_000, "he'd" to 20_000, "she'd" to 20_000,
            "we'd" to 15_000, "they'd" to 15_000, "ain't" to 15_000, "y'all" to 10_000,
            "gonna" to 30_000, "wanna" to 25_000, "gotta" to 20_000, "kinda" to 15_000,
            "sorta" to 10_000, "lemme" to 10_000, "gimme" to 10_000, "dunno" to 10_000,
            "c'mon" to 10_000, "ok" to 80_000, "okay" to 60_000, "yeah" to 70_000,
            "nah" to 15_000, "huh" to 25_000, "ugh" to 15_000, "hmm" to 15_000,
            "whoa" to 15_000, "wow" to 30_000, "hey" to 50_000, "oh" to 90_000,
            "uh" to 20_000, "um" to 20_000, "ah" to 40_000
        )

        // Common English adjectives, adverbs, and clause starters that follow "SO" (never "50").
        private val SO_FOLLOWERS: Set<String> = setOf(
            "good", "bad", "sorry", "much", "many", "sure", "hard", "fast", "cute", "close",
            "far", "long", "late", "cool", "weird", "tired", "scary", "happy", "sad", "angry",
            "strong", "easy", "big", "small", "nice", "kind", "true", "wrong", "right", "stupid",
            "funny", "hot", "cold", "warm", "bright", "dark", "loud", "quiet", "slow", "high",
            "low", "deep", "heavy", "light", "sweet", "bitter", "hungry", "thirsty", "sleepy",
            "lonely", "busy", "crazy", "insane", "awesome", "amazing", "beautiful", "pretty",
            "ugly", "weak", "mean", "rude", "shy", "nervous", "excited", "worried", "bored",
            "confused", "proud", "glad", "grateful", "thankful", "lucky", "unlucky", "important",
            "dangerous", "impossible", "unbelievable", "obvious", "simple", "different", "similar",
            "familiar", "strange", "creepy", "annoying", "embarrassing", "disgusting", "delicious",
            "tasty", "expensive", "cheap", "boring", "interesting", "tiring", "painful", "exhausted",
            "relieved", "shocked", "surprised", "disappointed", "frustrated", "jealous", "guilty",
            "innocent", "naive", "selfish", "reckless", "clumsy", "gentle", "soft", "smooth",
            "sharp", "clean", "dirty", "messy", "fresh", "dry", "wet", "full", "empty", "rich",
            "poor", "young", "old", "early", "soon", "often", "rarely", "well", "badly", "clearly",
            "easily", "quickly", "slowly", "quietly", "loudly", "carefully", "suddenly", "seriously",
            "really", "very", "damn", "freaking", "fucking", "bloody", "what", "that", "this",
            "it", "it's", "i", "i'm", "you", "you're", "we", "we're", "they", "they're", "he",
            "he's", "she", "she's", "there", "here", "now", "then", "please", "just", "don't",
            "can't", "won't", "didn't", "wasn't", "isn't"
        )

        // Common English verbs/auxiliaries that follow standalone "I" (never "1").
        private val I_FOLLOWERS: Set<String> = setOf(
            "am", "was", "were", "will", "would", "can", "could", "should", "must", "have",
            "had", "do", "did", "don't", "can't", "won't", "didn't", "couldn't", "wouldn't",
            "shouldn't", "haven't", "hadn't", "think", "know", "want", "need", "feel", "see",
            "hear", "like", "love", "hate", "hope", "wish", "guess", "mean", "just", "never",
            "always", "really", "still", "already", "almost", "only", "even", "might", "may",
            "got", "get", "made", "make", "took", "take", "gave", "give", "went", "go", "came",
            "come", "said", "say", "told", "tell", "asked", "ask", "found", "find", "left",
            "leave", "kept", "keep", "let", "tried", "try", "used", "use", "heard", "saw",
            "felt", "thought", "knew", "wanted", "needed", "promised", "swear", "bet", "wonder",
            "believe", "understand", "remember", "forgot", "forget"
        )

        @Volatile
        private var sharedAssetFreqMap: Map<String, Int>? = null

        private fun loadDictionaryFromAssets(context: Context): Map<String, Int> {
            sharedAssetFreqMap?.let { return it }
            val map = HashMap<String, Int>(32_768)
            map.putAll(EXTRA_COMMON_WORDS)
            try {
                context.assets.open(FREQ_DICT_ASSET).use { stream ->
                    BufferedReader(InputStreamReader(stream, Charsets.UTF_8)).use { reader ->
                        var line = reader.readLine()
                        while (line != null) {
                            val trimmed = line.trimStart('\uFEFF').trim()
                            val sep = trimmed.indexOf(' ')
                            if (sep > 0 && sep < trimmed.length - 1) {
                                val word = trimmed.substring(0, sep)
                                val freq = trimmed.substring(sep + 1).toIntOrNull()
                                if (freq != null && freq > 0) {
                                    val prev = map[word]
                                    if (prev == null || freq > prev) {
                                        map[word] = freq
                                    }
                                }
                            }
                            line = reader.readLine()
                        }
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to load $FREQ_DICT_ASSET; using fallback lexicon (${map.size} words)", t)
            }
            sharedAssetFreqMap = map
            return map
        }

        private fun logAddExp(a: Double, b: Double): Double {
            if (a <= NEG_INF * 0.5) return b
            if (b <= NEG_INF * 0.5) return a
            val hi = max(a, b)
            val lo = min(a, b)
            return hi + ln(1.0 + exp(lo - hi))
        }
    }

    @Volatile
    private var cachedFreq: Map<String, Int>? = preloadedFreq

    private fun getFreqMap(): Map<String, Int> {
        cachedFreq?.let { return it }
        synchronized(this) {
            cachedFreq?.let { return it }
            val loaded = assetLoader?.invoke() ?: EXTRA_COMMON_WORDS
            cachedFreq = loaded
            return loaded
        }
    }

    /** Preloads the 30k English frequency lexicon off the main thread. */
    fun prewarm() {
        getFreqMap()
    }

    /** Returns true if [wordLower] (or its possessive/plural stem) is in the 30k English lexicon. */
    fun isKnownEnglishWord(wordLower: String): Boolean {
        if (wordLower.isEmpty()) return false
        return lookupFreq(wordLower, getFreqMap()) > 0
    }

    private class BeamState(
        var logProbBlank: Double,
        var logProbNonBlank: Double,
        val lastTokenIndex: Int
    ) {
        fun totalLogProb(): Double = logAddExp(logProbBlank, logProbNonBlank)
    }

    /**
     * Decodes a PP-OCRv5 English softmax matrix `[timesteps, classCount]` using
     * CTC Prefix Beam Search + lexicon re-scoring + visual-confusion post-correction.
     */
    fun decodeCtcBeamSearch(
        values: FloatBuffer,
        timesteps: Int,
        classCount: Int,
        dictionary: List<String>
    ): PpOcrV5Engine.LineResult {
        if (timesteps <= 0 || classCount <= 1) return PpOcrV5Engine.LineResult("", 0f)
        val freqMap = getFreqMap()

        // Track greedy mean character confidence so PpOcrV5Engine confidence thresholds
        // stay calibrated identically to standard decodeCtc.
        var greedyConfSum = 0.0
        var greedyCharCount = 0
        var greedyLastIdx = -1

        var beams = HashMap<String, BeamState>(BEAM_WIDTH * 2)
        beams[""] = BeamState(logProbBlank = 0.0, logProbNonBlank = NEG_INF, lastTokenIndex = -1)

        val topIndices = IntArray(TOP_K)
        val topProbs = FloatArray(TOP_K)

        for (t in 0 until timesteps) {
            val base = t * classCount
            val blankProb = values.get(base)

            // Update greedy confidence stats
            var bestIdx = 0
            var bestVal = blankProb
            if (blankProb <= BLANK_FAST_PATH) {
                for (c in 1 until classCount) {
                    val v = values.get(base + c)
                    if (v > bestVal) {
                        bestVal = v
                        bestIdx = c
                    }
                }
            }
            if (bestIdx != 0 && bestIdx != greedyLastIdx) {
                greedyConfSum += bestVal
                greedyCharCount++
            }
            greedyLastIdx = bestIdx

            // Fast path: timestep is overwhelmingly blank (> 0.96)
            if (blankProb > BLANK_FAST_PATH) {
                val logBlank = ln(blankProb.toDouble().coerceAtLeast(1e-12))
                for (state in beams.values) {
                    val merged = logAddExp(state.logProbBlank, state.logProbNonBlank) + logBlank
                    state.logProbBlank = merged
                    state.logProbNonBlank = NEG_INF
                }
                continue
            }

            // Find top-K classes for this timestep
            var kCount = 0
            for (c in 0 until classCount) {
                val p = values.get(base + c)
                if (c != 0 && p < MIN_TOKEN_PROB) continue
                if (c == 0 && p < 1e-4f) continue

                if (kCount < TOP_K) {
                    var pos = kCount
                    while (pos > 0 && p > topProbs[pos - 1]) {
                        topProbs[pos] = topProbs[pos - 1]
                        topIndices[pos] = topIndices[pos - 1]
                        pos--
                    }
                    topProbs[pos] = p
                    topIndices[pos] = c
                    kCount++
                } else if (p > topProbs[TOP_K - 1]) {
                    var pos = TOP_K - 1
                    while (pos > 0 && p > topProbs[pos - 1]) {
                        topProbs[pos] = topProbs[pos - 1]
                        topIndices[pos] = topIndices[pos - 1]
                        pos--
                    }
                    topProbs[pos] = p
                    topIndices[pos] = c
                }
            }
            if (kCount == 0) {
                topIndices[0] = bestIdx
                topProbs[0] = bestVal.coerceAtLeast(1e-6f)
                kCount = 1
            }

            val nextBeams = HashMap<String, BeamState>(BEAM_WIDTH * 4)

            for ((prefix, state) in beams) {
                val totalLogP = state.totalLogProb()
                for (k in 0 until kCount) {
                    val idx = topIndices[k]
                    val prob = topProbs[k]
                    val logP = ln(prob.toDouble().coerceAtLeast(1e-12))

                    if (idx == 0) {
                        val existing = nextBeams[prefix]
                        val newBlank = totalLogP + logP
                        if (existing == null) {
                            nextBeams[prefix] = BeamState(newBlank, NEG_INF, state.lastTokenIndex)
                        } else {
                            existing.logProbBlank = logAddExp(existing.logProbBlank, newBlank)
                        }
                    } else {
                        val token = indexToToken(idx, dictionary) ?: continue
                        if (token == " " && prefix.isEmpty()) continue

                        if (idx == state.lastTokenIndex && prefix.isNotEmpty()) {
                            // Repeated char without intervening blank stays on same prefix
                            val stayExisting = nextBeams[prefix]
                            val stayNb = state.logProbNonBlank + logP
                            if (stayExisting == null) {
                                nextBeams[prefix] = BeamState(NEG_INF, stayNb, state.lastTokenIndex)
                            } else {
                                stayExisting.logProbNonBlank = logAddExp(stayExisting.logProbNonBlank, stayNb)
                            }
                            // Only extend to double char via the blank path
                            if (state.logProbBlank > NEG_INF * 0.5) {
                                val extended = prefix + token
                                val extNb = state.logProbBlank + logP
                                val extExisting = nextBeams[extended]
                                if (extExisting == null) {
                                    nextBeams[extended] = BeamState(NEG_INF, extNb, idx)
                                } else {
                                    extExisting.logProbNonBlank = logAddExp(extExisting.logProbNonBlank, extNb)
                                }
                            }
                        } else {
                            val extended = prefix + token
                            val extNb = totalLogP + logP
                            val extExisting = nextBeams[extended]
                            if (extExisting == null) {
                                nextBeams[extended] = BeamState(NEG_INF, extNb, idx)
                            } else {
                                extExisting.logProbNonBlank = logAddExp(extExisting.logProbNonBlank, extNb)
                            }
                        }
                    }
                }
            }

            // Prune to top BEAM_WIDTH beams
            if (nextBeams.size > BEAM_WIDTH) {
                val sorted = nextBeams.entries.sortedByDescending { it.value.totalLogProb() }
                beams = HashMap(BEAM_WIDTH * 2)
                for (i in 0 until BEAM_WIDTH) {
                    val entry = sorted[i]
                    beams[entry.key] = entry.value
                }
            } else {
                beams = nextBeams
            }
        }

        if (beams.isEmpty()) return PpOcrV5Engine.LineResult("", 0f)

        // Re-score top beams with English lexicon bonus
        var bestText = ""
        var bestScore = NEG_INF
        for ((rawText, state) in beams) {
            val trimmed = rawText.trim()
            val score = state.totalLogProb() + scoreEnglishLexicon(trimmed, freqMap)
            if (score > bestScore) {
                bestScore = score
                bestText = trimmed
            }
        }

        if (bestText.isEmpty()) return PpOcrV5Engine.LineResult("", 0f)

        val corrected = postCorrectLine(bestText)
        val confidence = if (greedyCharCount > 0) {
            (greedyConfSum / greedyCharCount).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
        return PpOcrV5Engine.LineResult(corrected, confidence)
    }

    private fun indexToToken(index: Int, dictionary: List<String>): String? = when {
        index <= dictionary.size -> dictionary[index - 1]
        index == dictionary.size + 1 -> " "
        else -> null
    }

    private fun scoreEnglishLexicon(text: String, freqMap: Map<String, Int>): Double {
        if (text.isEmpty()) return -1.0
        var bonus = 0.0
        val tokens = text.split(Regex("\\s+"))
        for (raw in tokens) {
            val core = stripPunctuation(raw).core
            if (core.isEmpty()) continue
            if (isPreservedNumericOrCode(core)) continue

            val lower = core.lowercase(Locale.US)
            val freq = lookupFreq(lower, freqMap)
            if (freq > 0) {
                // Strong preference for real frequent English words when CTC probabilities are close
                bonus += 0.22 * ln(freq.toDouble() + 10.0)
            } else {
                val hasLetter = lower.any { it in 'a'..'z' }
                val hasDigit = lower.any { it in '0'..'9' }
                if (hasLetter && hasDigit) {
                    // Penalize mixed letter-digit OCR artifacts like `60OD`, `G00D`, `1T'S`
                    bonus -= 2.2
                } else if (lower.length >= 3) {
                    bonus -= 0.45
                }
            }
        }
        return bonus
    }

    /**
     * Applies weighted visual-confusion, digit-letter, ligature, thin-letter recovery,
     * and context-aware bigram fixes to an English OCR line.
     */
    fun postCorrectLine(line: String): String {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) return trimmed

        val freqMap = getFreqMap()
        val rawTokens = trimmed.split(Regex("\\s+"))
        val corrected = ArrayList<String>(rawTokens.size)

        // Pass 1: Token-level correction
        for (raw in rawTokens) {
            corrected.add(correctSingleToken(raw, freqMap))
        }

        // Pass 2: Context-aware bigram correction (`50 GOOD... -> SO GOOD...`, `1 THINK -> I THINK`)
        for (i in 0 until corrected.size - 1) {
            val curParts = stripPunctuation(corrected[i])
            val nextParts = stripPunctuation(corrected[i + 1])
            if (curParts.core.isEmpty() || nextParts.core.isEmpty()) continue
            val nextLower = nextParts.core.lowercase(Locale.US)

            if (curParts.core == "50" && !curParts.trailing.contains('%') && !curParts.leading.any { it == '$' || it == '¥' || it == '€' || it == '£' }) {
                if (nextLower in SO_FOLLOWERS) {
                    val casedSo = matchReferenceCase("so", nextParts.core)
                    corrected[i] = curParts.leading + casedSo + curParts.trailing
                }
            } else if (curParts.core == "1" && !curParts.trailing.contains('%') && !curParts.leading.any { it == '$' || it == '¥' || it == '€' || it == '£' }) {
                if (nextLower in I_FOLLOWERS) {
                    corrected[i] = curParts.leading + "I" + curParts.trailing
                }
            }
        }

        return corrected.joinToString(" ")
    }

    private data class PunctParts(val leading: String, val core: String, val trailing: String)

    private fun stripPunctuation(token: String): PunctParts {
        var start = 0
        var end = token.length
        while (start < end && token[start] in LEADING_PUNCT) start++
        while (end > start && token[end - 1] in TRAILING_PUNCT) end--
        return PunctParts(
            leading = token.substring(0, start),
            core = token.substring(start, end),
            trailing = token.substring(end)
        )
    }

    private fun isPreservedNumericOrCode(core: String): Boolean {
        if (PURE_NUMBER_REGEX.matches(core)) return true
        if (ORDINAL_REGEX.matches(core)) return true
        if (NUMBER_WITH_UNIT_REGEX.matches(core)) return true
        if (SHORT_ALNUM_CODE_REGEX.matches(core)) return true
        return false
    }

    private fun lookupFreq(lower: String, freqMap: Map<String, Int>): Int {
        freqMap[lower]?.let { return it }
        // Check possessive forms (e.g. `world's`, `teacher's`)
        if (lower.endsWith("'s") && lower.length > 3) {
            freqMap[lower.dropLast(2)]?.let { return it }
        }
        // Check simple plural/past/gerund stems
        if (lower.endsWith("s") && lower.length > 4) {
            freqMap[lower.dropLast(1)]?.let { return (it / 4).coerceAtLeast(1) }
        }
        return 0
    }

    private fun correctSingleToken(raw: String, freqMap: Map<String, Int>): String {
        val parts = stripPunctuation(raw)
        val core = parts.core
        if (core.isEmpty() || core.length == 1) return raw
        if (isPreservedNumericOrCode(core)) return raw

        val lower = core.lowercase(Locale.US)
        if (lookupFreq(lower, freqMap) > 0) return raw

        // Tier A: Multi-character visual ligatures (`rn -> m`, `cl -> d`, `vv -> w`, `ii -> u`)
        val ligatureHit = tryLigatureFix(lower, freqMap)
        if (ligatureHit != null) {
            return parts.leading + applyOriginalCase(ligatureHit, core) + parts.trailing
        }

        // Tier B: Mixed digit + letter confusions (`60OD -> GOOD`, `D0N'T -> DON'T`, `1T'S -> IT'S`)
        val hasLetter = lower.any { it in 'a'..'z' }
        val hasDigit = lower.any { it in '0'..'9' }
        if (hasLetter && hasDigit) {
            val digitFix = tryMixedDigitFix(lower, freqMap)
            if (digitFix != null) {
                return parts.leading + applyOriginalCase(digitFix, core) + parts.trailing
            }
            return raw
        }

        // Only apply alphabetic OCR confusion fixes to pure letter/apostrophe words
        if (!lower.all { it in 'a'..'z' || it == '\'' }) return raw

        // Tier C: Weighted single-char visual confusion substitutions (`LSING -> USING`)
        val subHit = tryVisualSubstitutionFix(lower, freqMap)
        if (subHit != null) {
            return parts.leading + applyOriginalCase(subHit, core) + parts.trailing
        }

        // Tier C2: Repeated single-letter OCR drift (e.g. `Reqardinq -> Regarding` where all `q` -> `g`)
        if (lower.contains('q')) {
            val qToG = lower.replace('q', 'g')
            if (lookupFreq(qToG, freqMap) >= MIN_HIGH_CONFUSION_FREQ) {
                return parts.leading + applyOriginalCase(qToG, core) + parts.trailing
            }
        }

        // Tier D: Missing thin-letter insertion & accidental double-char deletion (`UNBELEVABLE -> UNBELIEVABLE`)
        if (lower.length >= 5) {
            val insertDeleteHit = tryThinInsertOrSpuriousDeleteFix(lower, freqMap)
            if (insertDeleteHit != null) {
                return parts.leading + applyOriginalCase(insertDeleteHit, core) + parts.trailing
            }
        }

        // Tier E: Jammed two-word split (e.g. `BODYAND -> BODY AND`, `BOTHMY -> BOTH MY`)
        if (lower.length >= 6 && !lower.contains('\'')) {
            val splitHit = tryJammedTwoWordSplit(lower, freqMap)
            if (splitHit != null) {
                val (leftW, rightW) = splitHit
                return parts.leading +
                    applyOriginalCase(leftW, core) + " " + applyOriginalCase(rightW, core) +
                    parts.trailing
            }
        }

        return raw
    }

    private fun tryLigatureFix(lower: String, freqMap: Map<String, Int>): String? {
        var bestWord: String? = null
        var bestFreq = 0
        for ((from, to) in MULTI_CHAR_LIGATURES) {
            var idx = lower.indexOf(from)
            while (idx >= 0) {
                val candidate = lower.substring(0, idx) + to + lower.substring(idx + from.length)
                val freq = lookupFreq(candidate, freqMap)
                if (freq >= MIN_LIGATURE_FREQ && freq > bestFreq) {
                    bestFreq = freq
                    bestWord = candidate
                }
                idx = lower.indexOf(from, idx + 1)
            }
        }
        return bestWord
    }

    private fun tryMixedDigitFix(lower: String, freqMap: Map<String, Int>): String? {
        val digitPositions = ArrayList<Int>(4)
        for (i in lower.indices) {
            if (lower[i] in '0'..'9') {
                if (!DIGIT_TO_LETTERS.containsKey(lower[i])) return null
                digitPositions.add(i)
                if (digitPositions.size > 4) return null
            }
        }
        if (digitPositions.isEmpty()) return null

        val chars = lower.toCharArray()
        var bestWord: String? = null
        var bestFreq = 0

        fun dfs(posIdx: Int) {
            if (posIdx == digitPositions.size) {
                val candidate = String(chars)
                val freq = lookupFreq(candidate, freqMap)
                if (freq >= MIN_DIGIT_MIX_FREQ && freq > bestFreq) {
                    bestFreq = freq
                    bestWord = candidate
                }
                return
            }
            val charPos = digitPositions[posIdx]
            val orig = lower[charPos]
            val replacements = DIGIT_TO_LETTERS[orig] ?: return
            for (rep in replacements) {
                chars[charPos] = rep
                dfs(posIdx + 1)
            }
            chars[charPos] = orig
        }

        dfs(0)
        return bestWord
    }

    private fun tryVisualSubstitutionFix(lower: String, freqMap: Map<String, Int>): String? {
        // For 2-letter words, only allow very common words (`it`, `in`, `is`, `if`, `to`, `so`, `no`, `do`, `go`)
        val isTwoChar = lower.length == 2
        val chars = lower.toCharArray()
        var bestWord: String? = null
        var bestScore = 0.0

        for (i in chars.indices) {
            val orig = chars[i]
            val confusions = VISUAL_CONFUSIONS[orig] ?: continue
            for ((rep, isHighPriority) in confusions) {
                chars[i] = rep
                val candidate = String(chars)
                val freq = lookupFreq(candidate, freqMap)
                val minRequired = when {
                    isTwoChar -> if (isHighPriority) 200_000 else Int.MAX_VALUE
                    isHighPriority -> MIN_HIGH_CONFUSION_FREQ
                    else -> MIN_GENERAL_CONFUSION_FREQ
                }
                if (freq >= minRequired) {
                    val weight = if (isHighPriority) 1.5 else 1.0
                    val score = freq.toDouble() * weight
                    if (score > bestScore) {
                        bestScore = score
                        bestWord = candidate
                    }
                }
            }
            chars[i] = orig
        }
        return bestWord
    }

    private fun tryThinInsertOrSpuriousDeleteFix(lower: String, freqMap: Map<String, Int>): String? {
        var bestWord: String? = null
        var bestFreq = 0

        // 1. Missing thin letter insertion (e.g. `UNBELEVABLE -> UNBELIEVABLE`)
        for (i in 1 until lower.length) {
            for (ch in THIN_INSERT_CHARS) {
                val candidate = lower.substring(0, i) + ch + lower.substring(i)
                val freq = lookupFreq(candidate, freqMap)
                if (freq >= MIN_INSERT_DELETE_FREQ && freq > bestFreq) {
                    bestFreq = freq
                    bestWord = candidate
                }
            }
        }

        // 2. Accidental double-char deletion (skip expressive 3+ repeats like `NOOOO`)
        if (bestWord == null && lower.length >= 6 && !hasTripleRepeat(lower)) {
            for (i in 1 until lower.length) {
                if (lower[i] == lower[i - 1]) {
                    val candidate = lower.substring(0, i) + lower.substring(i + 1)
                    val freq = lookupFreq(candidate, freqMap)
                    if (freq >= MIN_INSERT_DELETE_FREQ && freq > bestFreq) {
                        bestFreq = freq
                        bestWord = candidate
                    }
                }
            }
        }

        return bestWord
    }

    private fun tryJammedTwoWordSplit(lower: String, freqMap: Map<String, Int>): Pair<String, String>? {
        var bestPair: Pair<String, String>? = null
        var bestScore = 0L
        for (split in 2..(lower.length - 2)) {
            val left = lower.substring(0, split)
            val right = lower.substring(split)
            // Require at least one 3+ letter side and very high frequency on both halves
            // so proper names like `Higuchi` or `Lilliana` are never split.
            if (left.length < 3 && right.length < 3) continue
            val lf = freqMap[left] ?: 0
            val rf = freqMap[right] ?: 0
            val minLeft = if (left.length == 2) 150_000 else 15_000
            val minRight = if (right.length == 2) 150_000 else 15_000
            if (lf >= minLeft && rf >= minRight) {
                val score = min(lf.toLong(), rf.toLong())
                if (score > bestScore) {
                    bestScore = score
                    bestPair = left to right
                }
            }
        }
        return bestPair
    }

    private fun hasTripleRepeat(s: String): Boolean {
        for (i in 2 until s.length) {
            if (s[i] == s[i - 1] && s[i] == s[i - 2]) return true
        }
        return false
    }

    private fun applyOriginalCase(replacementLower: String, original: String): String {
        val letters = original.filter { it.isLetter() }
        if (letters.isEmpty()) return replacementLower.uppercase(Locale.US)
        if (letters.all { it.isUpperCase() }) {
            return replacementLower.uppercase(Locale.US)
        }
        if (letters.first().isUpperCase() && letters.drop(1).all { it.isLowerCase() }) {
            return replacementLower.replaceFirstChar { it.uppercase(Locale.US) }
        }
        return replacementLower
    }

    private fun matchReferenceCase(wordLower: String, referenceWord: String): String {
        val letters = referenceWord.filter { it.isLetter() }
        return when {
            letters.isNotEmpty() && letters.all { it.isUpperCase() } -> wordLower.uppercase(Locale.US)
            letters.isNotEmpty() && letters.first().isUpperCase() -> wordLower.replaceFirstChar { it.uppercase(Locale.US) }
            else -> wordLower
        }
    }
}
