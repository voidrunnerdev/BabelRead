package com.example.service

import java.util.Locale

/**
 * Stage-2 hybrid classifier separating Manga Sound Effects (SFX / onomatopoeia)
 * from genuine non-bubble free-text dialogue (`text_free`, e.g. "BOTH MY BODY AND SOUL!").
 *
 * Designed to complement YOLO11s-seg / RT-DETR visual detection with zero extra model
 * size and < 0.1 ms latency per block:
 * - Japanese/CJK: pure Katakana/Hiragana without Kanji or sentence grammar -> SFX (COO rule).
 * - English/Latin: curated manga SFX lexicon + elongated/hyphenated SFX patterns +
 *   dialogue function-word & 30k English dictionary verification.
 */
internal object MangaSfxClassifier {

    private val SFX_LEXICON: Set<String> = setOf(
        // Impacts, hits, explosions
        "bam", "bang", "bash", "blam", "bonk", "boom", "bop", "bump", "clack", "clang",
        "clap", "clash", "clatter", "click", "clink", "clomp", "clonk", "clunk", "crack",
        "crackle", "crash", "crunch", "fump", "jab", "jolt", "kaboom", "kerplunk", "klang",
        "knock", "krak", "krakoom", "pow", "slam", "slap", "slash", "smack", "smash",
        "snap", "splat", "splash", "squelch", "squish", "stomp", "thud", "thump", "thwack",
        "whack", "wham", "whump",
        // Motion, air, speed, weapons
        "flap", "flash", "flick", "flip", "flomp", "flop", "flutter", "fwoom", "fwoosh",
        "poof", "pop", "puff", "rip", "rustle", "scrape", "scratch", "shatter", "shing",
        "shove", "shuffle", "slide", "slosh", "spark", "step", "swish", "swoosh", "tap",
        "vroom", "whir", "whish", "whoosh", "woosh", "wiggle", "wobble", "yank", "zap",
        "zing", "zip", "zoom",
        // Ambient, liquids, mechanical
        "beep", "boing", "buzz", "chatter", "chomp", "creak", "ding", "dong", "drip",
        "drop", "fizz", "gurgle", "hiss", "honk", "hum", "jingle", "munch", "pat", "patter",
        "ping", "plop", "rattle", "roar", "rumble", "screech", "sizzle", "slurp", "tick",
        "tock", "ting", "tinkle",
        // Facial / silent manga action SFX (very common in English scanlations)
        "badump", "blink", "doki", "fidget", "gasp", "glance", "glare", "gogogo", "grab",
        "grin", "grip", "groan", "growl", "grumble", "grunt", "gulp", "huff", "menacing",
        "peek", "scoff", "shiver", "shriek", "sigh", "smirk", "snarl", "snicker", "sniff",
        "snort", "sob", "stare", "throb", "tremble", "twitch", "wheeze", "whimper", "whine",
        "whisper", "yelp",
        // Short vocal/noise SFX
        "sfx", "fx", "shh", "psst", "grr", "bzz", "zzz", "tch", "tsk", "pfft", "mph",
        "hmph", "eek", "ack", "urk", "gyaa", "kyah", "nyah", "bwaa", "tada"
    )

    private val DIALOGUE_FUNCTION_WORDS: Set<String> = setOf(
        "i", "you", "me", "my", "mine", "we", "us", "our", "he", "him", "his", "she", "her",
        "they", "them", "their", "it", "its", "is", "am", "are", "was", "were", "be", "been",
        "do", "does", "did", "can", "could", "will", "would", "should", "must", "may", "might",
        "have", "has", "had", "not", "no", "yes", "don't", "can't", "won't", "didn't", "isn't",
        "aren't", "wasn't", "weren't", "haven't", "hasn't", "wouldn't", "couldn't", "shouldn't",
        "i'm", "it's", "you're", "we're", "they're", "he's", "she's", "that's", "what's",
        "there's", "here's", "let's", "i'll", "you'll", "i've", "i'd", "what", "why", "how",
        "who", "where", "when", "which", "this", "that", "these", "those", "the", "a", "an",
        "and", "or", "but", "if", "so", "for", "with", "from", "to", "of", "in", "on", "at",
        "by", "as", "into", "about", "both", "all", "some", "any", "every", "each", "more",
        "most", "very", "too", "just", "only", "even", "still", "never", "always", "already",
        "now", "then", "here", "there", "please", "sorry", "thank", "thanks", "help", "stop",
        "wait", "come", "go", "going", "gonna", "wanna", "gotta", "know", "think", "want",
        "need", "feel", "love", "hate", "save", "kill", "die", "live", "look", "see", "hear",
        "tell", "say", "said", "make", "take", "give", "get", "got", "let", "really", "actually"
    )

    private val CONSONANT_ONLY_SFX_REGEX = Regex("^[bcdfghjklmnpqrstvwxz]{3,}$")
    private val PURE_KANA_SFX_REGEX = Regex("^[\\u3040-\\u30FFーッっ・…!！?？\\s~〜]+$")
    private val KANJI_REGEX = Regex("[\\u4E00-\\u9FFF]")
    private val JP_SENTENCE_HINT_REGEX = Regex("(です|ます|ない|だ[よ!！。]?|かな|って|けど|から|でしょ|。|\\?|？)")

    /**
     * Returns true when [text] is very likely a sound effect / onomatopoeia rather than
     * translatable dialogue. Only applies strict free-text filtering when [isBubble] is false.
     */
    fun isLikelySoundEffect(
        text: String,
        isBubble: Boolean,
        isKnownEnglishWord: ((String) -> Boolean)? = null
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return true
        // Inside an actual speech bubble, never drop text via the free-text SFX classifier.
        if (isBubble) return false

        // 1. Japanese / CJK free-text check (COO dataset principle: SFX has no Kanji)
        val hasKana = clean.any { it.code in 0x3040..0x30FF }
        val hasKanji = KANJI_REGEX.containsMatchIn(clean)
        if (hasKana && !hasKanji) {
            if (JP_SENTENCE_HINT_REGEX.containsMatchIn(clean)) return false
            val kanaOnly = clean.filter { it.code in 0x3040..0x30FF || it == 'ー' }
            if (PURE_KANA_SFX_REGEX.matches(clean) && kanaOnly.length <= 10) {
                return true
            }
        }
        if (hasKanji) return false

        // 2. Latin / English free-text analysis (also split on ':' so labels like "NOTES:PREGNANT" are tokenized)
        val rawTokens = clean.split(Regex("[\\s:]+")).filter { it.isNotBlank() }
        if (rawTokens.isEmpty()) return true

        val normalizedTokens = rawTokens.mapNotNull { normalizeLatinToken(it) }
        if (normalizedTokens.isEmpty()) return true

        // Check if every token is an SFX word (including hyphenated like "BA-DUMP", "KRA-KOOM", "TAP-TAP")
        if (normalizedTokens.all { isSfxToken(it) }) {
            return true
        }

        // Repeated identical single short word without dialogue function words (e.g. "PAT PAT", "STEP STEP")
        if (normalizedTokens.size in 2..3 &&
            normalizedTokens.distinct().size == 1 &&
            normalizedTokens[0] !in DIALOGUE_FUNCTION_WORDS &&
            (isSfxToken(normalizedTokens[0]) || normalizedTokens[0].length <= 4)
        ) {
            return true
        }

        // Strong positive dialogue signals: contains any English dialogue function word
        val hasFunctionWord = normalizedTokens.any { it in DIALOGUE_FUNCTION_WORDS }
        if (hasFunctionWord && normalizedTokens.size >= 2) {
            return false
        }

        // Check dictionary coverage when lexicon lookup is available
        if (isKnownEnglishWord != null) {
            var knownNonSfx = 0
            var explicitSfx = 0
            for (tok in normalizedTokens) {
                if (isSfxToken(tok)) {
                    explicitSfx++
                } else if (tok in DIALOGUE_FUNCTION_WORDS || isKnownEnglishWord(tok)) {
                    knownNonSfx++
                }
            }
            if (normalizedTokens.size >= 2) {
                // Never drop multi-word character/profile captions containing proper names
                // (e.g. "3RD YEAR - REIKAEN MATSURI", "NOTES:PREGNANT") as SFX.
                // Reject only if majority are explicit SFX tokens, or zero words are known AND short.
                if (explicitSfx * 2 >= normalizedTokens.size) return true
                if (knownNonSfx > 0) return false
                val totalLetters = normalizedTokens.sumOf { it.count(Char::isLetter) }
                return totalLetters < 10
            } else {
                // Single free-text word: reject if SFX or short unknown gibberish
                val single = normalizedTokens[0]
                if (isSfxToken(single)) return true
                if (single !in DIALOGUE_FUNCTION_WORDS && !isKnownEnglishWord(single)) {
                    // Preserve long OCR-joined labels (e.g. "NOTES:PREGNANT" or "3RDYEAR-MAKINO")
                    return single.count(Char::isLetter) < 10
                }
            }
        }

        return false
    }

    private fun normalizeLatinToken(raw: String): String? {
        val stripped = raw.trim { !it.isLetterOrDigit() && it != '\'' && it != '-' }
        if (stripped.isEmpty()) return null
        return stripped.lowercase(Locale.US)
    }

    internal fun isSfxToken(tokenLower: String): Boolean {
        if (tokenLower in SFX_LEXICON) return true
        val noHyphen = tokenLower.replace("-", "")
        if (noHyphen in SFX_LEXICON) return true

        // Check hyphenated compound SFX: "BA-DUMP", "TA-DA", "TAP-TAP", "KRA-KOOM"
        if ('-' in tokenLower) {
            val parts = tokenLower.split('-').filter { it.isNotEmpty() }
            if (parts.size >= 2 && parts.all { p ->
                    p in SFX_LEXICON ||
                        collapseRepeats(p, 2) in SFX_LEXICON ||
                        collapseRepeats(p, 1) in SFX_LEXICON ||
                        (p.length <= 3 && p !in DIALOGUE_FUNCTION_WORDS)
                }
            ) {
                return true
            }
        }

        // Elongated SFX: "BOOOOM" -> "boom", "WHOOOOSH" -> "whoosh", "SHHHHH" -> "shh", "GRRRRR" -> "grr"
        val collapsed2 = collapseRepeats(noHyphen, 2)
        val collapsed1 = collapseRepeats(noHyphen, 1)
        if (collapsed2 in SFX_LEXICON || collapsed1 in SFX_LEXICON) return true

        // Consonant-only noise/SFX ("BZZZT", "GRRR", "KRRR", "PFFT", "SHHH", "TSK", "TCH", "ZVRRT")
        if (CONSONANT_ONLY_SFX_REGEX.matches(noHyphen)) return true

        return false
    }

    private fun collapseRepeats(s: String, maxRun: Int): String {
        if (s.length <= maxRun) return s
        val sb = StringBuilder(s.length)
        var run = 0
        var prev = '\u0000'
        for (ch in s) {
            if (ch == prev) {
                run++
                if (run <= maxRun) sb.append(ch)
            } else {
                prev = ch
                run = 1
                sb.append(ch)
            }
        }
        return sb.toString()
    }
}
