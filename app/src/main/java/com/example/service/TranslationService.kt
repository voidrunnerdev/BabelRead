package com.example.service

import com.example.util.BubbleContourExtractor
import com.example.util.ContourScanlineProfile

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.BlurMaskFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.util.Log
import com.example.data.db.TranslationCorrectionDao
import com.example.i18n.TranslationLanguages
import com.example.util.BubbleLayoutGeometry
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import com.google.mlkit.vision.text.japanese.JapaneseTextRecognizerOptions
import com.google.mlkit.vision.text.korean.KoreanTextRecognizerOptions
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class TextBlockObj(
    val originalText: String,
    val translatedText: String,
    val boundingBox: Rect,
    val bubbleBox: Rect = boundingBox,
    val isBubble: Boolean,
    val isDarkBubble: Boolean = false,
    val normalizedLeft: Float = 0f,
    val normalizedTop: Float = 0f,
    val normalizedWidth: Float = 0f,
    val normalizedHeight: Float = 0f,
    val backgroundColor: Int? = null,
    // Raw detector/heuristic bubble bounds, distinct from the text layout box.
    val layoutBox: Rect = bubbleBox,
    val translationSucceeded: Boolean = true,
    // Pixel coordinate space used by OCR and all rectangles above.
    val coordinateImageWidth: Int = 0,
    val coordinateImageHeight: Int = 0,
    val contourProfile: ContourScanlineProfile? = null,
    val sampledTextColor: Int? = null,
    val sampledOutlineColor: Int? = null,
    val isLeftAligned: Boolean = false
)

data class TranslationRequest(
    val id: String,
    val text: String,
    val maxCharsHint: Int? = null,
    val shapeHint: String? = null
)
data class TranslationResult(val id: String, val translatedText: String?, val error: String? = null) {
    val succeeded: Boolean get() = !translatedText.isNullOrBlank()
}

data class TranslationOutcome(
    val results: List<TranslationResult>,
    val warning: String? = null
)

data class BubbleAnalysis(
    val isBubble: Boolean,
    val isDarkBubble: Boolean
)

class TranslationService(
    private val correctionDao: TranslationCorrectionDao,
    context: Context
) {
    private val appContext = context.applicationContext
    private val ppOcrV5EngineLazy = lazy { PpOcrV5Engine(appContext, PpOcrV5Engine.Variant.MULTILINGUAL) }
    private val ppOcrV5Engine: PpOcrV5Engine by ppOcrV5EngineLazy
    private val ppOcrV5EnglishEngineLazy = lazy { PpOcrV5Engine(appContext, PpOcrV5Engine.Variant.ENGLISH_ONLY) }
    private val ppOcrV5EnglishEngine: PpOcrV5Engine by ppOcrV5EnglishEngineLazy
    private val aotInpainterEngineLazy = lazy { AotInpainterEngine(appContext) }
    private val aotInpainterEngine: AotInpainterEngine by aotInpainterEngineLazy
    private val englishLexicon: EnglishOcrPostProcessor by lazy { EnglishOcrPostProcessor(appContext) }
    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()
    private val geminiClient = client.newBuilder()
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val deepLSemaphore = Semaphore(3)
    private val cascadeSemaphore = Semaphore(4)

    companion object {
        private const val TAG = "BabelRead_TL"
        private const val GEMINI_MODEL_TIMEOUT_MS = 30_000L
        private const val GEMINI_TOTAL_TIMEOUT_MS = 60_000L
        private val MIXED_ALNUM_TOKEN_REGEX = Regex("[A-Za-z0-9'’]+")
        private val LEGIT_ALNUM_TOKEN_REGEX = Regex(
            """^(?:\d+(?:st|nd|rd|th|d|k|kg|km|cm|mm|m|px|am|pm|hr|hrs|min|sec|s|h|x|gb|mb|fps|hz|v|w)|[A-Za-z]{1,2}\d{1,3}|[A-Za-z]\d[A-Za-z])$""",
            RegexOption.IGNORE_CASE
        )
        private val SHORT_OCR_FIXED_WORDS = setOf(
            "TO", "NO", "SO", "GO", "DO", "IN", "IS", "IT", "IF", "OF", "ON", "OR", "OH", "BE", "ME", "HE", "WE"
        )
        private val ELONGATED_DIALOGUE_REGEX = Regex("^(?:n[o]{2,}|o{2,}h+|a{2,}h+|h+m{2,}|s+h{2,})$")
        private const val LATIN_VOWELS = "aeiouyäöüı"
        private val THREE_REPEAT_CHAR_REGEX = Regex("(.)\\1{2,}")
        private val REPEATED_SYLLABLE_2_4_REGEX = Regex("^([a-z]{2,4})\\1+$")
        private val REPEATED_SYLLABLE_1_3_REGEX = Regex("^([a-z]{1,3})\\1{2,}$")
        private val RARE_DOUBLE_LETTER_REGEX = Regex("([iujkqvwxy])\\1")
        private val ALLOWED_REPEATED_SYLLABLES = setOf("mama", "papa", "dada", "baba", "haha", "hehe", "hahaha", "hehehe", "byebye", "tata")
        private val ALLOWED_DOUBLE_AA_WORDS = setOf("isaac", "aaron", "bazaar", "naan", "aardvark", "maam")
        private val ALLOWED_RARE_DOUBLE_WORDS = setOf("skiing", "hawaii", "vacuum", "continuum")
        private val LATIN_SFX_WORDS = setOf(
            "whoosh", "woosh", "swoosh", "fwoosh", "swish", "raaw", "raawr", "rawr",
            "roaaar", "roar", "grr", "grrr", "grrrr", "kjj", "kjjj", "bzzt", "bzz", "bzzz",
            "zzz", "bam", "blam", "bang", "kaboom", "kablam", "boom", "booom", "baboom",
            "pow", "wham", "whack", "smack", "thud", "thump", "crash", "smash", "slash",
            "clang", "clank", "clink", "clunk", "crackle", "crunch", "chomp", "splat",
            "sploosh", "plop", "drip", "fizz", "sizzle", "shing", "shwing", "zing", "zap",
            "zoom", "zooom", "vroom", "vrooom", "boing", "bonk", "poof", "puff", "snort",
            "slurp", "gulp", "rumble", "creak", "squeak", "screech", "shriek", "hiss",
            "purr", "meow", "woof", "arf", "chirp", "tock", "boop", "honk", "kapow",
            "thwack", "fwip", "fshh", "kshh", "pshh", "brrr", "doki", "badump",
            "gyaa", "gyaaa", "kyaa", "kyaaa", "waaa", "uraa", "oraa", "dododo", "gogogo",
            "kerplunk", "krak", "kraak", "skree", "tsk"
        )
        private val COMMON_SINGLE_WORD_DIALOGUE = setOf(
            "yes", "no", "wait", "what", "why", "who", "where", "when", "how",
            "stop", "help", "hey", "hi", "hello", "bye", "goodbye", "okay", "ok",
            "please", "thanks", "sorry", "here", "there", "look", "listen", "run",
            "go", "come", "stay", "leave", "move", "hurry", "careful", "quiet",
            "silence", "enough", "never", "always", "really", "seriously", "sure",
            "fine", "right", "wrong", "true", "false", "good", "great", "nice",
            "cool", "awesome", "wow", "damn", "dammit", "damnit", "hell", "crap",
            "alright", "bastard", "bastards", "idiot", "idiots", "moron", "fool",
            "liar", "die", "dead", "kill", "promise", "shut", "crazy", "insane",
            "weird", "stupid", "useless", "pathetic", "coward", "trust", "believe",
            "forget", "remember", "understand", "explain", "answer", "danger",
            "warning", "win", "lost", "done", "ready", "now", "soon",
            "later", "today", "tonight", "tomorrow", "sir", "boss", "master",
            "lord", "lady", "miss", "king", "queen", "sensei", "senpai", "brother",
            "sister", "mom", "dad", "mother", "father", "friend", "enemy",
            "impossible", "unbelievable", "incredible", "amazing", "perfect",
            "exactly", "maybe", "actually", "finally", "meanwhile", "earlier",
            "prologue", "epilogue", "continued", "end", "welcome", "oops", "huh",
            "hmm", "pardon", "excuse", "attack", "dodge", "duck", "jump", "fire",
            "shoot", "retreat", "surrender", "save", "protect", "escape", "wake",
            "sleep", "speak", "talk", "hold", "grab", "catch", "open", "close",
            "break", "check", "nothing", "something", "everything", "anything",
            "nobody", "someone", "everyone", "mine", "yours", "this", "that",
            "it", "me", "us", "them", "you", "we", "he", "she", "they", "up",
            "i", "a", "ah", "eh", "oh", "ha", "ne", "evet", "hayır", "tamam",
            "dur", "bekle", "yardım", "kim", "neden", "nasıl", "nerede", "hı", "ya"
        )

        private fun isLikelySfxLatinToken(lettersOnly: String): Boolean {
            if (lettersOnly.isEmpty()) return false
            val lower = lettersOnly.lowercase(Locale.ROOT)
            if (lower in COMMON_SINGLE_WORD_DIALOGUE) return false
            if (lower in LATIN_SFX_WORDS) return true
            if (lower.length >= 3 && lower.none { it in LATIN_VOWELS }) return true
            if (THREE_REPEAT_CHAR_REGEX.containsMatchIn(lower)) return true
            if (REPEATED_SYLLABLE_2_4_REGEX.matches(lower) && lower !in ALLOWED_REPEATED_SYLLABLES) return true
            if (REPEATED_SYLLABLE_1_3_REGEX.matches(lower) && lower !in ALLOWED_REPEATED_SYLLABLES) return true
            if (lower.contains("aa") && lower !in ALLOWED_DOUBLE_AA_WORDS) return true
            if (RARE_DOUBLE_LETTER_REGEX.containsMatchIn(lower) && lower !in ALLOWED_RARE_DOUBLE_WORDS) return true
            return false
        }

        val latinRecognizer by lazy {
            try {
                TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
            } catch (e: Exception) {
                null
            }
        }
        val japaneseRecognizer by lazy {
            try {
                TextRecognition.getClient(JapaneseTextRecognizerOptions.Builder().build())
            } catch (e: Exception) {
                null
            }
        }
        val koreanRecognizer by lazy {
            try {
                TextRecognition.getClient(KoreanTextRecognizerOptions.Builder().build())
            } catch (e: Exception) {
                null
            }
        }
        val chineseRecognizer by lazy {
            try {
                TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
            } catch (e: Exception) {
                null
            }
        }
    }

    private val translatorCache = ConcurrentHashMap<String, Translator>()
    private val translatorMutexes = ConcurrentHashMap<String, Mutex>()
    // ML Kit TextRecognizer tasks do not expose cancellation. Keep a timed-out
    // task serialized until its completion callback releases this permit.
    private val recognizerTaskSemaphore = Semaphore(1)
    private val mlKitCompletionExecutor = Executor { command -> command.run() }
    // Tracks short-lived cache access and active/waiting per-language users.
    private val translatorLifecycleMutex = Mutex()
    private val translatorCloseMutex = Mutex()
    private val translatorCleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var translatorCleanupInProgress = false
    private var activeTranslatorLeases = 0
    private var translatorsAvailable = CompletableDeferred(Unit)
    private var noActiveTranslatorLeases = CompletableDeferred<Unit>().apply { complete(Unit) }

    private data class TranslatorLease(val translator: Translator, val mutex: Mutex)

    /** Defers recycling an owned bitmap until every ML Kit task using it completes. */
    private class BitmapRecycleGuard(private val bitmap: Bitmap) {
        private val lock = Any()
        private var activeTasks = 0
        private var recycleRequested = false
        private var recycleClaimed = false

        private fun claimRecycleIfReady(): Boolean {
            if (recycleRequested && activeTasks == 0 && !recycleClaimed) {
                recycleClaimed = true
                return true
            }
            return false
        }

        fun retainForTask() {
            synchronized(lock) {
                check(!recycleRequested && !bitmap.isRecycled) { "Bitmap recycling already requested" }
                activeTasks++
            }
        }

        fun releaseFromTask() {
            val shouldRecycle = synchronized(lock) {
                check(activeTasks > 0) { "Bitmap task lease released more than once" }
                activeTasks--
                claimRecycleIfReady()
            }
            if (shouldRecycle && !bitmap.isRecycled) bitmap.recycle()
        }

        fun recycleWhenSafe() {
            val shouldRecycle = synchronized(lock) {
                recycleRequested = true
                claimRecycleIfReady()
            }
            if (shouldRecycle && !bitmap.isRecycled) bitmap.recycle()
        }
    }

    private class GeminiHttpException(
        val statusCode: Int,
        message: String
    ) : IOException(message)

    private class GeminiBatchParseException(
        message: String,
        cause: Throwable? = null
    ) : IOException(message, cause)

    data class RectAndText(val rect: Rect, val text: String)

    /** OCR satırlarını bozmadan normalize eder. */
    fun cleanOcrArtifacts(rawText: String, originLang: String = "İngilizce"): String {
        if (rawText.isBlank()) return rawText
        var text = rawText.trim()
        val isCjkSource = originLang.equals("Japonca", ignoreCase = true) ||
                originLang.equals("Korece", ignoreCase = true) ||
                originLang.equals("Çince", ignoreCase = true)

        // Join only words split by a line-break hyphen (e.g. "trans-\\nlation").
        // Keep ordinary hyphens and short tokens such as "L is" intact.
        text = text.replace(
            Regex("([A-Za-zğüşıöçĞÜŞİÖÇ]+)-[ \\t]*\\r?\\n[ \\t]*([A-Za-zğüşıöçĞÜŞİÖÇ]+)"),
            "$1$2"
        )
        text = text.replace(Regex("[_~`|^]+"), " ")
        // 1. Panel/maddeleme işaretli kalıntı numaralar (örn: "1.", "1)", "1:", "1-")
        text = text.replace(Regex("""^[0-9]{1,2}[\s]*[.)\]:-]+[\s]*(?=\p{L})"""), "")
        // 2. Yanında küçük harf olan kalıntı sıra/panel numaraları (örn: "1 uUhm...", "2 bekle...")
        // Meşru büyük harfli cümleleri (örn: "2 HAFTA ÖNCE") ve saf sayıları korur.
        text = text.replace(Regex("""^[0-9]{1,2}\s+(?=[a-z\p{Ll}])"""), "")
        if (!isCjkSource) {
            text = text.replace(Regex("[\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff\\uac00-\\ud7af]"), "")
            text = fixMixedLetterDigitOcrConfusions(text)
        } else {
            text = text.replace(Regex("[\\p{Cntrl}&&[^\n\t]]"), "")
        }
        return text.replace("\\s+".toRegex(), " ").trim()
    }

    /**
     * Manga fontlarında sık görülen harf-rakam OCR karışıklıklarını (örn. "60OD" -> "GOOD",
     * "D0N'T" -> "DON'T", "1T'S" -> "IT'S", "5URE" -> "SURE", "W0RLD" -> "WORLD") düzeltir.
     * Saf sayılara ve meşru alfanümerik ifadelere (1st, 2nd, 3rd, 3D, 4K, 50kg, 10pm, A1, B2) dokunmaz.
     */
    internal fun fixMixedLetterDigitOcrConfusions(text: String): String {
        if (text.none { it.isDigit() } || text.none { it.isLetter() }) return text
        return MIXED_ALNUM_TOKEN_REGEX.replace(text) { match ->
            val token = match.value
            val hasLetter = token.any { it.isLetter() }
            val hasDigit = token.any { it.isDigit() }
            if (!hasLetter || !hasDigit) return@replace token
            if (LEGIT_ALNUM_TOKEN_REGEX.matches(token)) return@replace token
            val letters = token.filter { it.isLetter() }
            val digits = token.filter { it.isDigit() }
            if (digits.any { it !in "013568" }) return@replace token
            val upperLetters = letters.count { it.isUpperCase() }
            val preferUpper = upperLetters * 2 >= letters.length
            val candidate = buildString(token.length) {
                for ((idx, ch) in token.withIndex()) {
                    val mapped = when (ch) {
                        '0' -> if (preferUpper) 'O' else 'o'
                        '6' -> if (preferUpper) 'G' else 'g'
                        '1' -> if (preferUpper || idx == 0) 'I' else 'l'
                        '5' -> if (preferUpper) 'S' else 's'
                        '8' -> if (preferUpper) 'B' else 'b'
                        '3' -> if (preferUpper) 'E' else 'e'
                        else -> ch
                    }
                    append(mapped)
                }
            }
            if (token.length <= 2) {
                val upperCand = candidate.uppercase(Locale.ROOT)
                if (upperCand in SHORT_OCR_FIXED_WORDS) candidate else token
            } else {
                candidate
            }
        }
    }

    /**
     * SFX (ses efekti), çizim kalıntısı ve OCR çöp metinlerini eler.
     */
    fun isValidDialogueText(text: String, isBubble: Boolean): Boolean {
        val clean = text.trim()
        if (clean.isEmpty()) return false

        if (clean.none { it.isLetter() }) return false
        if (clean.matches(Regex("^(p\\.?\\s*)?\\d{1,4}$", RegexOption.IGNORE_CASE))) return false

        val shortDialogue = clean.trimEnd('.', ',', '!', '?', ' ').lowercase(Locale.ROOT)
        if (shortDialogue in setOf("ah", "eh", "oh", "ha", "hı", "hmm", "ne", "ya", "hey", "hayır", "evet", "no", "yes")) {
            return true
        }
        if (ELONGATED_DIALOGUE_REGEX.matches(shortDialogue)) return true

        if (clean.length == 1) {
            val ch = clean[0]
            val isCjk = (ch.code in 0x3040..0x9FAF) || (ch.code in 0xAC00..0xD7AF)
            return isCjk || clean.equals("I", ignoreCase = true) || clean.equals("A", ignoreCase = true) || clean.equals("O", ignoreCase = true)
        }

        val lower = clean.lowercase(Locale.ROOT)
        if (lower.contains("xxx") || lower.contains("xxxx")) return false
        val words = clean.split("\\s+".toRegex()).filter { it.isNotBlank() }
        if (words.isEmpty()) return false

        if (words.any { w ->
            val wLetters = w.filter { it.isLetter() }
            wLetters.length >= 2 && wLetters.all { it.lowercaseChar() == 'x' }
        }) {
            return false
        }
        val strippedLetters = clean.filter { it.isLetter() }
        if (strippedLetters.length >= 2 && strippedLetters.all { it.lowercaseChar() == 'x' }) {
            return false
        }

        val totalNonSpace = clean.count { !it.isWhitespace() }
        val letterRatio = clean.count { it.isLetter() }.toFloat() / totalNonSpace.toFloat()
        if (letterRatio < 0.35f) return false

        if (words.size == 1) {
            val w = words[0].filter { it.isLetter() }
            val isCjk = w.any { (it.code in 0x3040..0x9FAF) || (it.code in 0xAC00..0xD7AF) }
            if (!isCjk) {
                if (isLikelySfxLatinToken(w)) return false
                if (!isBubble) {
                    val wLower = w.lowercase(Locale.ROOT)
                    if (w.length <= 2 && wLower !in COMMON_SINGLE_WORD_DIALOGUE) {
                        return false
                    }
                    if (w.length in 3..10 && wLower !in COMMON_SINGLE_WORD_DIALOGUE) {
                        return false
                    }
                }
            }
        } else if (words.size in 2..3) {
            val letterTokens = words.map { token -> token.filter { it.isLetter() } }.filter { it.isNotEmpty() }
            val hasCjk = letterTokens.any { token ->
                token.any { (it.code in 0x3040..0x9FAF) || (it.code in 0xAC00..0xD7AF) }
            }
            if (!hasCjk && letterTokens.isNotEmpty() && letterTokens.all { isLikelySfxLatinToken(it) }) {
                return false
            }
        }
        if (!isBubble && MangaSfxClassifier.isLikelySoundEffect(
                text = clean,
                isBubble = false,
                isKnownEnglishWord = { word -> englishLexicon.isKnownEnglishWord(word) }
            )
        ) {
            return false
        }
        return true
    }

    /** Returns true for common unchanged reactions and likely proper-name tokens. */
    private fun isLikelyUntranslatableToken(text: String): Boolean {
        val clean = text.trim()
        val token = clean.trim { !it.isLetterOrDigit() }.lowercase(Locale.ROOT)
        if (token in setOf("ok", "okay", "ah", "oh", "eh", "hmm", "hm", "huh", "hah", "ha", "uh", "um", "mm")) {
            return true
        }
        if (ELONGATED_DIALOGUE_REGEX.matches(token)) return true

        val possibleName = clean.trim { !it.isLetterOrDigit() && it != '-' && it != '\'' && it != '’' }
        if (clean.any(Char::isWhitespace) || possibleName.length !in 3..40) return false

        val hyphenatedName = Regex("^[\\p{Lu}][\\p{L}\\p{M}'’]*(?:-[\\p{Lu}]?[\\p{L}\\p{M}'’]+)+$")
        if (hyphenatedName.matches(possibleName)) return true

        // A single capitalized word can also be an ordinary command or reaction.
        // Exclude common dialogue words before treating it as a likely name.
        val commonDialogueWords = setOf(
            "come", "enough", "fine", "go", "goodbye", "hello", "help", "here", "how",
            "leave", "listen", "look", "move", "never", "no", "okay", "please", "really",
            "right", "run", "sorry", "stay", "stop", "sure", "thanks", "there", "wait",
            "what", "when", "where", "who", "why", "wow", "yes"
        )
        val isAllCaps = possibleName.any(Char::isLetter) &&
            possibleName.all { !it.isLetter() || it.isUpperCase() }
        if (isAllCaps) return false
        return possibleName.matches(Regex("^[\\p{Lu}][\\p{L}\\p{M}'’]+$")) &&
            possibleName.lowercase(Locale.ROOT) !in commonDialogueWords
    }

    fun enhanceContrast(src: Bitmap): Bitmap {
        val bmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val colorMatrix = ColorMatrix()
        colorMatrix.setSaturation(0f)
        val contrast = 1.85f
        val translate = (-0.5f * contrast + 0.5f) * 255f
        val matrix = floatArrayOf(
            contrast, 0f, 0f, 0f, translate,
            0f, contrast, 0f, 0f, translate,
            0f, 0f, contrast, 0f, translate,
            0f, 0f, 0f, 1f, 0f
        )
        colorMatrix.postConcat(ColorMatrix(matrix))
        paint.colorFilter = ColorMatrixColorFilter(colorMatrix)
        canvas.drawBitmap(src, 0f, 0f, paint)
        return bmp
    }

    fun invertAndEnhance(src: Bitmap): Bitmap {
        val bmp = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val contrast = 1.85f
        val translate = (0.5f * contrast + 0.5f) * 255f
        val matrix = floatArrayOf(
            -contrast, 0f, 0f, 0f, translate,
            0f, -contrast, 0f, 0f, translate,
            0f, 0f, -contrast, 0f, translate,
            0f, 0f, 0f, 1f, 0f
        )
        paint.colorFilter = ColorMatrixColorFilter(ColorMatrix(matrix))
        canvas.drawBitmap(src, 0f, 0f, paint)
        return bmp
    }

    fun detectRealLanguage(blocks: List<RectAndText>, defaultLanguage: String): String {
        val combinedText = blocks.joinToString(" ") { it.text }
        var hangulCount = 0
        var kanaCount = 0
        var hanziCount = 0
        var latinCount = 0
        for (ch in combinedText) {
            val code = ch.code
            when {
                (code in 0xAC00..0xD7AF) || (code in 0x1100..0x11FF) -> hangulCount++
                (code in 0x3040..0x309F) || (code in 0x30A0..0x30FF) -> kanaCount++
                (code in 0x4E00..0x9FAF) -> hanziCount++
                (ch in 'A'..'Z') || (ch in 'a'..'z') -> latinCount++
            }
        }
        return when {
            hangulCount >= 2 -> "Korece"
            kanaCount >= 2 -> "Japonca"
            hanziCount >= 3 && kanaCount == 0 && hangulCount == 0 && defaultLanguage.equals("Çince", ignoreCase = true) -> "Çince"
            (hanziCount + kanaCount) >= 3 -> "Japonca"
            latinCount > 15 && kanaCount == 0 && hangulCount == 0 && hanziCount == 0 -> {
                val code = TranslationLanguages.codeForDisplayName(defaultLanguage)
                if (code == "ja" || code == "ko" || code == "zh") "İngilizce" else defaultLanguage
            }
            else -> defaultLanguage
        }
    }

    suspend fun performOcr(
        bitmap: Bitmap,
        originLanguage: String,
        ocrEngine: String = "ML Kit"
    ): List<RectAndText> {
        if (isRegionOcrEngine(ocrEngine)) {
            Log.w(TAG, "$ocrEngine is region-based; whole-page OCR requires RT-DETR/YOLO regions")
            return emptyList()
        }
        return performOcr(bitmap, originLanguage, applyPageMarginFilter = true)
    }

    fun isPpOcrEnglishEngine(engine: String): Boolean =
        engine.equals("PP-OCRv5 EN", ignoreCase = true) ||
            engine.equals("PARSeq", ignoreCase = true) ||
            engine.equals("PARSeq EN", ignoreCase = true)

    fun isPpOcrEngine(engine: String): Boolean =
        engine.equals("PP-OCRv5", ignoreCase = true)

    fun isRegionOcrEngine(engine: String): Boolean =
        isPpOcrEnglishEngine(engine) || isPpOcrEngine(engine)

    fun isOcrEngineAvailable(ocrEngine: String): Boolean = when {
        isPpOcrEnglishEngine(ocrEngine) -> ppOcrV5EnglishEngine.isReady()
        isPpOcrEngine(ocrEngine) -> ppOcrV5Engine.isReady()
        else -> true
    }

    fun isPpOcrEnglishModelInstalled(): Boolean =
        PpOcrV5Engine.hasModelAsset(appContext, PpOcrV5Engine.Variant.ENGLISH_ONLY)

    /**
     * Fetches the live catalog of Gemini models available to the user's API key
     * via `GET /v1beta/models` and filters to `generateContent`-capable text models.
     */
    suspend fun fetchAvailableGeminiModels(apiKey: String): Result<List<GeminiModelInfo>> =
        withContext(Dispatchers.IO) {
            val trimmedKey = apiKey.trim()
            if (trimmedKey.isEmpty()) {
                return@withContext Result.failure(
                    IllegalStateException("Modelleri listelemek için önce Gemini API anahtarını girin.")
                )
            }
            try {
                val collected = mutableListOf<GeminiModelInfo>()
                var pageToken: String? = null
                var pageCount = 0
                do {
                    currentCoroutineContext().ensureActive()
                    val url = buildString {
                        append("https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000")
                        if (!pageToken.isNullOrBlank()) {
                            append("&pageToken=")
                            append(URLEncoder.encode(pageToken, "UTF-8"))
                        }
                    }
                    val request = Request.Builder()
                        .url(url)
                        .header("x-goog-api-key", trimmedKey)
                        .get()
                        .build()
                    val (pageModels, nextToken) = executeCancellable(request, geminiClient).use { response ->
                        if (!response.isSuccessful) {
                            val msg = when (response.code) {
                                400, 401, 403 -> "Gemini API anahtarı geçersiz veya yetkisiz (HTTP ${response.code})."
                                429 -> "Gemini API istek sınırına ulaşıldı (HTTP 429). Biraz sonra tekrar deneyin."
                                else -> "Modeller alınamadı (HTTP ${response.code})."
                            }
                            throw IOException(msg)
                        }
                        val body = response.body?.string()
                            ?: throw IOException("Gemini API boş yanıt döndürdü.")
                        GeminiModelCatalog.parseModelsPage(body)
                    }
                    collected.addAll(pageModels)
                    pageToken = nextToken
                    pageCount++
                } while (!pageToken.isNullOrBlank() && pageCount < 5)

                Result.success(GeminiModelCatalog.sortForPicker(collected))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Gemini model listesi alınamadı: ${e.message}")
                Result.failure(e)
            }
        }

    suspend fun prewarmOcrEngine(ocrEngine: String): Boolean {
        return when {
            isPpOcrEnglishEngine(ocrEngine) -> ppOcrV5EnglishEngine.prewarm()
            isPpOcrEngine(ocrEngine) -> ppOcrV5Engine.prewarm()
            else -> false
        }
    }

    private suspend fun performOcr(
        bitmap: Bitmap,
        originLanguage: String,
        applyPageMarginFilter: Boolean,
        inputBitmapRecycleGuard: BitmapRecycleGuard? = null
    ): List<RectAndText> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width < 10 || bitmap.height < 10) {
            return@withContext emptyList()
        }
        val origW = bitmap.width
        val origH = bitmap.height
        val isJapanese = originLanguage.equals("Japonca", ignoreCase = true)
        val isKorean = originLanguage.equals("Korece", ignoreCase = true)
        val isChinese = originLanguage.equals("Çince", ignoreCase = true)
        val isRtl = isJapanese

        if (origH > origW * 2.2f && origH > 2400) {
            return@withContext performTiledOcr(bitmap, originLanguage)
        }

        val targetScale = if (origW < 1300) (1300f / origW).coerceIn(1.0f, 1.6f) else 1.0f
        var scanBitmap = bitmap
        var actualScale = 1.0f
        if (targetScale > 1.05f) {
            try {
                scanBitmap = Bitmap.createScaledBitmap(bitmap, (origW * targetScale).toInt(), (origH * targetScale).toInt(), true)
                actualScale = scanBitmap.width.toFloat() / origW.toFloat()
            } catch (_: OutOfMemoryError) {
                scanBitmap = bitmap
                actualScale = 1.0f
            }
        }
        val scanBitmapRecycleGuard = if (scanBitmap !== bitmap) {
            BitmapRecycleGuard(scanBitmap)
        } else {
            inputBitmapRecycleGuard
        }

        suspend fun scanWithRecognizer(
            scanBmp: Bitmap,
            recognizer: com.google.mlkit.vision.text.TextRecognizer,
            scaleFactor: Float,
            recycleGuard: BitmapRecycleGuard?
        ): List<RectAndText> {
            val image = try {
                InputImage.fromBitmap(scanBmp, 0)
            } catch (e: Exception) {
                return emptyList()
            }
            recognizerTaskSemaphore.acquire()
            val resourcesReleased = AtomicBoolean(false)
            var bitmapRetained = false
            var taskOwnsPermit = false
            fun releaseTaskResources() {
                if (resourcesReleased.compareAndSet(false, true)) {
                    if (bitmapRetained) recycleGuard?.releaseFromTask()
                    recognizerTaskSemaphore.release()
                }
            }
            return try {
                suspendCancellableCoroutine { continuation ->
                    if (!continuation.isActive) return@suspendCancellableCoroutine
                    recycleGuard?.retainForTask()
                    bitmapRetained = recycleGuard != null
                    val task = try {
                        recognizer.process(image)
                    } catch (e: Exception) {
                        releaseTaskResources()
                        Log.w(TAG, "Recognizer start failed: ${e.message}")
                        if (continuation.isActive) continuation.resume(emptyList())
                        return@suspendCancellableCoroutine
                    }
                    task.addOnCompleteListener(mlKitCompletionExecutor) {
                        releaseTaskResources()
                    }
                    // From here, the ML Kit task owns the permit even if the
                    // waiting coroutine times out or is cancelled.
                    taskOwnsPermit = true
                    task.addOnSuccessListener(mlKitCompletionExecutor) { visionText ->
                        if (!continuation.isActive) return@addOnSuccessListener
                        try {
                            val detected = mutableListOf<RectAndText>()
                            for (block in visionText.textBlocks) {
                                val box = block.boundingBox ?: continue
                                val rawText = block.text.trim()
                                if (rawText.isBlank()) continue
                                if (box.width().toLong() * box.height().toLong() > (scanBmp.width.toLong() * scanBmp.height.toLong() * 0.65)) continue
                                if (isJapanese && block.lines.size > 1) {
                                    for (line in block.lines) {
                                        val lBox = line.boundingBox ?: continue
                                        val lText = line.text.trim()
                                        if (lText.isBlank()) continue
                                        val origLeft = (lBox.left / scaleFactor).toInt().coerceIn(0, origW - 1)
                                        val origTop = (lBox.top / scaleFactor).toInt().coerceIn(0, origH - 1)
                                        val origRight = (lBox.right / scaleFactor).toInt().coerceIn(origLeft + 1, origW)
                                        val origBottom = (lBox.bottom / scaleFactor).toInt().coerceIn(origTop + 1, origH)
                                        detected.add(RectAndText(Rect(origLeft, origTop, origRight, origBottom), lText))
                                    }
                                } else {
                                    val origLeft = (box.left / scaleFactor).toInt().coerceIn(0, origW - 1)
                                    val origTop = (box.top / scaleFactor).toInt().coerceIn(0, origH - 1)
                                    val origRight = (box.right / scaleFactor).toInt().coerceIn(origLeft + 1, origW)
                                    val origBottom = (box.bottom / scaleFactor).toInt().coerceIn(origTop + 1, origH)
                                    val fullBlockText = if (block.lines.size > 1) {
                                        // Preserve line endings so cleanOcrArtifacts can repair
                                        // words split by a line-end hyphen before whitespace is flattened.
                                        block.lines.joinToString("\n") { it.text.trim() }
                                    } else {
                                        rawText
                                    }
                                    detected.add(RectAndText(Rect(origLeft, origTop, origRight, origBottom), fullBlockText))
                                }
                            }
                            continuation.resume(detected)
                        } catch (e: Exception) {
                            Log.w(TAG, "Recognizer result handling failed: ${e.message}")
                            if (continuation.isActive) continuation.resume(emptyList())
                        }
                    }
                    task.addOnFailureListener(mlKitCompletionExecutor) { e ->
                        if (continuation.isActive) {
                            Log.w(TAG, "Recognizer note: ${e.message}")
                            continuation.resume(emptyList())
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptyList()
            } finally {
                if (!taskOwnsPermit) releaseTaskResources()
            }
        }

        val collectedBlocks = mutableListOf<RectAndText>()
        try {
            val primaryBlocks = when {
                isJapanese && japaneseRecognizer != null -> scanWithRecognizer(scanBitmap, japaneseRecognizer!!, actualScale, scanBitmapRecycleGuard)
                isKorean && koreanRecognizer != null -> scanWithRecognizer(scanBitmap, koreanRecognizer!!, actualScale, scanBitmapRecycleGuard)
                isChinese && chineseRecognizer != null -> scanWithRecognizer(scanBitmap, chineseRecognizer!!, actualScale, scanBitmapRecycleGuard)
                else -> emptyList()
            }
            collectedBlocks.addAll(primaryBlocks)

            if (latinRecognizer != null) {
                val hasRealCjk = collectedBlocks.any { b ->
                    b.text.any { ch -> (ch.code in 0x3040..0x9FAF) || (ch.code in 0xAC00..0xD7AF) }
                }
                val shouldScanLatin = collectedBlocks.isEmpty() || !hasRealCjk || (!isJapanese && !isKorean && !isChinese)
                if (shouldScanLatin) {
                    val latinBlocks = scanWithRecognizer(scanBitmap, latinRecognizer!!, actualScale, scanBitmapRecycleGuard)
                    for (lb in latinBlocks) {
                        val lbArea = (lb.rect.width().toLong() * lb.rect.height().toLong()).coerceAtLeast(1)
                        val alreadyCovered = collectedBlocks.any { exist ->
                            val interL = max(exist.rect.left, lb.rect.left)
                            val interT = max(exist.rect.top, lb.rect.top)
                            val interR = min(exist.rect.right, lb.rect.right)
                            val interB = min(exist.rect.bottom, lb.rect.bottom)
                            val interW = max(0, interR - interL)
                            val interH = max(0, interB - interT)
                            (interW.toLong() * interH.toLong()) > lbArea * 0.45f
                        }
                        if (!alreadyCovered) {
                            collectedBlocks.add(lb)
                        }
                    }
                }
            }

            val retryRecognizer = when {
                isJapanese -> japaneseRecognizer ?: latinRecognizer
                isKorean -> koreanRecognizer ?: latinRecognizer
                isChinese -> chineseRecognizer ?: latinRecognizer
                else -> latinRecognizer
            }
            if (collectedBlocks.isEmpty() && retryRecognizer != null) {
                var enhancedBmp: Bitmap? = null
                var enhancedBitmapRecycleGuard: BitmapRecycleGuard? = null
                try {
                    enhancedBmp = enhanceContrast(scanBitmap)
                    enhancedBitmapRecycleGuard = BitmapRecycleGuard(enhancedBmp)
                    val retryPass = scanWithRecognizer(enhancedBmp, retryRecognizer, actualScale, enhancedBitmapRecycleGuard)
                    collectedBlocks.addAll(retryPass)
                } finally {
                    enhancedBitmapRecycleGuard?.recycleWhenSafe()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "OCR pass error: ${e.message}")
        } finally {
            if (scanBitmap !== bitmap) {
                scanBitmapRecycleGuard?.recycleWhenSafe()
            }
        }

        val cleanedBlocks = collectedBlocks.map {
            RectAndText(it.rect, cleanOcrArtifacts(it.text, originLanguage))
        }.filter { block ->
            val topThreshold = origH * 0.035f
            val bottomThreshold = origH * 0.965f
            val isMarginCredit = (block.rect.bottom < topThreshold) || (block.rect.top > bottomThreshold)
            !applyPageMarginFilter || !isMarginCredit
        }

        // Keep OCR regions separate until the reader has a chance to associate them
        // with the detector's actual bubble boxes. Geometry-only clustering here can
        // irreversibly join text from two neighboring balloons.
        val nonCollidingBlocks = resolveCollidingBlocks(cleanedBlocks)
        val rowHeight = max(30, (origH * 0.035f).toInt())
        val sortedBlocks = nonCollidingBlocks.sortedWith(Comparator { a, b ->
            val rowA = a.rect.top / rowHeight
            val rowB = b.rect.top / rowHeight
            if (rowA != rowB) {
                rowA.compareTo(rowB)
            } else {
                if (isRtl) b.rect.right.compareTo(a.rect.right) else a.rect.left.compareTo(b.rect.left)
            }
        })
        sortedBlocks
    }

    private suspend fun performTiledOcr(bitmap: Bitmap, originLanguage: String): List<RectAndText> {
        val origW = bitmap.width
        val origH = bitmap.height
        val tileH = 1400
        val overlap = 450
        val allResults = mutableListOf<RectAndText>()
        val step = tileH - overlap
        val lastStart = (origH - tileH).coerceAtLeast(0)
        val tileStarts = mutableListOf<Int>()
        var nextStart = 0
        while (nextStart < lastStart) {
            tileStarts.add(nextStart)
            nextStart += step
        }
        tileStarts.add(lastStart)
        if (tileStarts.size >= 3 && lastStart - tileStarts[tileStarts.lastIndex - 1] < step / 2) {
            tileStarts.removeAt(tileStarts.lastIndex - 1)
        }

        for (y in tileStarts) {
            val h = min(tileH, origH - y)
            val tile = try {
                Bitmap.createBitmap(bitmap, 0, y, origW, h)
            } catch (_: Exception) {
                null
            }
            if (tile != null) {
                val tileRecycleGuard = BitmapRecycleGuard(tile)
                try {
                    val tileBlocks = performOcr(
                        tile,
                        originLanguage,
                        applyPageMarginFilter = false,
                        inputBitmapRecycleGuard = tileRecycleGuard
                    )
                    for (b in tileBlocks) {
                        val shifted = Rect(b.rect.left, b.rect.top + y, b.rect.right, b.rect.bottom + y)
                        allResults.add(RectAndText(shifted, b.text))
                    }
                } finally {
                    tileRecycleGuard.recycleWhenSafe()
                }
            }
        }
        val topThreshold = origH * 0.035f
        val bottomThreshold = origH * 0.965f
        val deduplicated = resolveCollidingBlocks(allResults).filter { block ->
            block.rect.bottom >= topThreshold && block.rect.top <= bottomThreshold
        }
        // Tile overlap can produce duplicates, but defer paragraph grouping until the
        // caller can use bubble detections as a stronger grouping signal.
        val rowHeight = max(30, (origH * 0.035f).toInt())
        val isRtl = originLanguage.equals("Japonca", ignoreCase = true)
        return deduplicated.sortedWith(Comparator { a, b ->
            val rowA = a.rect.top / rowHeight
            val rowB = b.rect.top / rowHeight
            if (rowA != rowB) rowA.compareTo(rowB)
            else if (isRtl) b.rect.right.compareTo(a.rect.right)
            else a.rect.left.compareTo(b.rect.left)
        })
    }

    /**
     * Bölge OCR: tüm sayfayı taramak yerine yalnızca verilen (YOLO'nun bulduğu
     * balon/metin) bölgeleri kırpıp okur. Kırpma payı kenardaki yazıları
     * kurtarır; çakışan kırpmaların kopyaları sonda ayıklanır.
     */
    suspend fun performRegionOcr(
        bitmap: Bitmap,
        regions: List<Rect>,
        originLanguage: String,
        ocrEngine: String = "ML Kit"
    ): List<RectAndText> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || regions.isEmpty()) return@withContext emptyList()
        if (isRegionOcrEngine(ocrEngine)) {
            val isEnglishVariant = isPpOcrEnglishEngine(ocrEngine)
            val activePpEngine = if (isEnglishVariant) ppOcrV5EnglishEngine else ppOcrV5Engine
            if (!activePpEngine.isReady()) {
                if (isEnglishVariant) {
                    Log.w(TAG, "PP-OCRv5 EN recognizer is unavailable, falling back to ML Kit")
                    return@withContext performOcr(bitmap, originLanguage, applyPageMarginFilter = true)
                }
                Log.e(TAG, "$ocrEngine recognizer is unavailable")
                throw IllegalStateException("PP-OCRv5 recognizer could not be loaded")
            }
            val ppResults = mutableListOf<RectAndText>()
            for (region in regions) {
                currentCoroutineContext().ensureActive()
                if (region.isEmpty) continue
                val marginX = max(4, (region.width() * 0.04f).toInt())
                val marginY = max(4, (region.height() * 0.04f).toInt())
                val expanded = Rect(
                    (region.left - marginX).coerceAtLeast(0),
                    (region.top - marginY).coerceAtLeast(0),
                    (region.right + marginX).coerceAtMost(bitmap.width),
                    (region.bottom + marginY).coerceAtMost(bitmap.height)
                )
                if (expanded.width() < 8 || expanded.height() < 8) continue
                ppResults.addAll(
                    activePpEngine.recognizeBlock(bitmap, expanded, originLanguage).map {
                        RectAndText(it.rect, cleanOcrArtifacts(it.text, originLanguage))
                    }
                )
            }
            return@withContext resolveCollidingBlocks(ppResults)
        }
        val results = mutableListOf<RectAndText>()
        for (region in regions) {
            if (region.isEmpty) continue
            val marginX = max(12, (region.width() * 0.08f).toInt())
            val marginY = max(12, (region.height() * 0.08f).toInt())
            val left = (region.left - marginX).coerceAtLeast(0)
            val top = (region.top - marginY).coerceAtLeast(0)
            val right = (region.right + marginX).coerceAtMost(bitmap.width)
            val bottom = (region.bottom + marginY).coerceAtMost(bitmap.height)
            if (right - left < 8 || bottom - top < 8) continue
            val crop = try {
                Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
            } catch (_: Exception) {
                null
            } ?: continue
            val cropGuard = if (crop !== bitmap) BitmapRecycleGuard(crop) else null
            try {
                val blocks = performOcr(
                    crop,
                    originLanguage,
                    applyPageMarginFilter = false,
                    inputBitmapRecycleGuard = cropGuard
                )
                for (block in blocks) {
                    results.add(
                        RectAndText(
                            Rect(
                                block.rect.left + left,
                                block.rect.top + top,
                                block.rect.right + left,
                                block.rect.bottom + top
                            ),
                            block.text
                        )
                    )
                }
            } finally {
                cropGuard?.recycleWhenSafe()
            }
        }
        resolveCollidingBlocks(results)
    }

    /**
     * Scans outside [existingBubbleRects] and [excludeSfx] using PP-OCRv5 DBNet
     * (normal + conditional inverted pass) to recover missed semi-transparent
     * webtoon bubbles and free text on dark panels, clusters nearby lines, and
     * runs recognition through the active [PpOcrV5Engine].
     */
    suspend fun performFallbackLineScanAndOcr(
        bitmap: Bitmap,
        existingBubbleRects: List<Rect>,
        excludeSfx: List<Rect>,
        originLanguage: String,
        ocrEngine: String
    ): List<RectAndText> = withContext(Dispatchers.Default) {
        if (bitmap.isRecycled || bitmap.width < 8 || bitmap.height < 8) return@withContext emptyList()
        if (!isRegionOcrEngine(ocrEngine)) return@withContext emptyList()

        val isEnglishVariant = isPpOcrEnglishEngine(ocrEngine)
        val activePpEngine = if (isEnglishVariant) ppOcrV5EnglishEngine else ppOcrV5Engine
        if (!activePpEngine.isReady()) return@withContext emptyList()

        val excludeRegions = (existingBubbleRects + excludeSfx).filter { !it.isEmpty }
        val missingLines = activePpEngine.detectMissingPageLines(
            bitmap = bitmap,
            excludeRegions = excludeRegions,
            includeInvertedPass = true
        )
        if (missingLines.isEmpty()) return@withContext emptyList()

        val validLineRects = missingLines
            .map { Rect(it.rect) }
            .filter { it.width() >= 8 && it.height() >= 8 }
        if (validLineRects.isEmpty()) return@withContext emptyList()

        val candidateRegions = groupFallbackLineRegions(validLineRects, bitmap)
        val recovered = ArrayList<RectAndText>()
        for (region in candidateRegions) {
            currentCoroutineContext().ensureActive()
            if (region.isEmpty) continue
            val marginX = max(8, (region.width() * 0.08f).toInt())
            val marginY = max(8, (region.height() * 0.08f).toInt())
            val expanded = Rect(
                (region.left - marginX).coerceAtLeast(0),
                (region.top - marginY).coerceAtLeast(0),
                (region.right + marginX).coerceAtMost(bitmap.width),
                (region.bottom + marginY).coerceAtMost(bitmap.height)
            )
            if (expanded.width() < 8 || expanded.height() < 8) continue

            val recognized = activePpEngine.recognizeBlock(bitmap, expanded, originLanguage)
            for (item in recognized) {
                if (item.rect.isEmpty || overlapsAnyExcludeRegion(item.rect, excludeRegions)) continue
                val cleaned = cleanOcrArtifacts(item.text, originLanguage)
                if (cleaned.isBlank()) continue
                val hasCjk = cleaned.any {
                    it.code in 0x3040..0x9FAF || it.code in 0xAC00..0xD7AF
                }
                if (!hasCjk && cleaned.count { it.isLetterOrDigit() } <= 1) continue
                val analysis = analyzeBubble(bitmap, item.rect)
                if (!isValidDialogueText(cleaned, isBubble = analysis.isBubble || analysis.isDarkBubble)) continue
                recovered.add(RectAndText(item.rect, cleaned))
            }
        }
        resolveCollidingBlocks(recovered)
    }

    private fun groupFallbackLineRegions(lineRects: List<Rect>, bitmap: Bitmap): List<Rect> {
        if (lineRects.size <= 1) return lineRects.map { Rect(it) }
        val sorted = lineRects
            .map { Rect(it) }
            .sortedWith(compareBy<Rect> { it.top }.thenBy { it.left })
            .toMutableList()
        val shortSide = min(bitmap.width, bitmap.height).toFloat()
        val scale = max(0.5f, shortSide / 1000f)
        val maxGroupWidth = (bitmap.width * 0.55f).toInt().coerceAtLeast(64)
        val maxGroupHeight = (bitmap.height * 0.30f).toInt().coerceAtLeast(64)

        var i = 0
        while (i < sorted.size) {
            var merged: Boolean
            do {
                merged = false
                val current = sorted[i]
                var j = i + 1
                while (j < sorted.size) {
                    val other = sorted[j]
                    val unionW = max(current.right, other.right) - min(current.left, other.left)
                    val unionH = max(current.bottom, other.bottom) - min(current.top, other.top)
                    if (unionW <= maxGroupWidth && unionH <= maxGroupHeight &&
                        shouldMergeFallbackLines(current, other, bitmap, scale)
                    ) {
                        current.union(other)
                        sorted.removeAt(j)
                        merged = true
                        break
                    }
                    j++
                }
            } while (merged)
            i++
        }
        return sorted
    }

    private fun shouldMergeFallbackLines(a: Rect, b: Rect, bitmap: Bitmap, scale: Float): Boolean {
        val w1 = a.width().toFloat()
        val h1 = a.height().toFloat()
        val w2 = b.width().toFloat()
        val h2 = b.height().toFloat()
        val overlapX = (min(a.right, b.right) - max(a.left, b.left)).toFloat()
        val overlapY = (min(a.bottom, b.bottom) - max(a.top, b.top)).toFloat()
        val gapX = max(0f, -overlapX)
        val gapY = max(0f, -overlapY)

        val stackedHorizontally = (overlapX >= min(w1, w2) * 0.20f ||
            abs(a.exactCenterX() - b.exactCenterX()) <= max(w1, w2) * 0.45f) &&
            gapY <= max(h1, h2) * 1.8f
        val sideBySide = overlapY >= min(h1, h2) * 0.35f &&
            gapX <= max(h1, h2) * 1.6f
        val verticalColumns = h1 > w1 * 1.5f && h2 > w2 * 1.5f &&
            overlapY >= min(h1, h2) * 0.25f &&
            gapX <= max(w1, w2) * 1.8f

        if (!stackedHorizontally && !sideBySide && !verticalColumns) return false
        return !hasBalloonDividerBetween(a, b, bitmap, scale)
    }

    private fun overlapsAnyExcludeRegion(rect: Rect, excludeRegions: List<Rect>): Boolean {
        val rectArea = rect.width().toLong() * rect.height()
        if (rectArea <= 0L) return true
        for (exclude in excludeRegions) {
            if (exclude.isEmpty) continue
            val interLeft = max(rect.left, exclude.left)
            val interTop = max(rect.top, exclude.top)
            val interRight = min(rect.right, exclude.right)
            val interBottom = min(rect.bottom, exclude.bottom)
            if (interRight <= interLeft || interBottom <= interTop) continue
            val interArea = (interRight - interLeft).toLong() * (interBottom - interTop)
            val excludeArea = exclude.width().toLong() * exclude.height()
            val unionArea = rectArea + excludeArea - interArea
            val iou = if (unionArea > 0L) interArea.toFloat() / unionArea else 0f
            val coverage = interArea.toFloat() / rectArea
            if (iou > 0.30f || coverage > 0.45f) return true
        }
        return false
    }

    fun clusterAdjacentBlocks(
        blocks: List<RectAndText>,
        bitmap: Bitmap,
        detectedBubbles: List<Rect> = emptyList()
    ): List<RectAndText> {
        if (blocks.size <= 1) return blocks
        data class TextGroup(
            var block: RectAndText,
            // Keep the assigned bubble identity stable as the group's bounds grow;
            // an unassigned group adopts its sibling's identity on merge.
            var bubbleIndex: Int?,
            // Preserve column orientation; the merged envelope may no longer be narrow.
            val isVerticalCjkColumn: Boolean
        )

        fun isCjkText(text: String): Boolean = text.any {
            it.code in 0x3040..0x9FAF || it.code in 0xAC00..0xD7AF
        }

        fun isVerticalCjkColumn(block: RectAndText): Boolean =
            isCjkText(block.text) && block.rect.height() > block.rect.width() * 1.5f

        val columnBucketPx = max(24, (bitmap.width / 24))
        fun compareReadingOrder(a: RectAndText, b: RectAndText): Int {
            val aVert = isVerticalCjkColumn(a)
            val bVert = isVerticalCjkColumn(b)
            if (aVert != bVert) return if (aVert) -1 else 1
            if (aVert) {
                val aCol = a.rect.centerX() / columnBucketPx
                val bCol = b.rect.centerX() / columnBucketPx
                return bCol.compareTo(aCol).takeIf { it != 0 }
                    ?: a.rect.top.compareTo(b.rect.top).takeIf { it != 0 }
                    ?: b.rect.right.compareTo(a.rect.right)
            }
            return a.rect.top.compareTo(b.rect.top).takeIf { it != 0 }
                ?: a.rect.left.compareTo(b.rect.left)
        }

        fun overlapFraction(rect: Rect, bubble: Rect): Float {
            val left = max(rect.left, bubble.left)
            val top = max(rect.top, bubble.top)
            val right = min(rect.right, bubble.right)
            val bottom = min(rect.bottom, bubble.bottom)
            val intersection = (right - left).coerceAtLeast(0).toLong() *
                (bottom - top).coerceAtLeast(0).toLong()
            val area = (rect.width().toLong() * rect.height()).coerceAtLeast(1L)
            return intersection.toFloat() / area
        }

        // Assign each OCR block once. A weak 12% overlap is not sufficient: a
        // block needs its center inside the bubble or at least half its area in it.
        fun assignedBubbleIndex(rect: Rect): Int? {
            if (detectedBubbles.isEmpty()) return null
            val scored = detectedBubbles.mapIndexedNotNull { index, rawBubble ->
                val bubble = Rect(rawBubble)
                if (bubble.isEmpty) return@mapIndexedNotNull null
                val centerInside = bubble.contains(rect.centerX(), rect.centerY())
                val coverage = overlapFraction(rect, bubble)
                if (!centerInside && coverage < 0.50f) return@mapIndexedNotNull null
                val score = coverage + if (centerInside) 0.10f else 0f
                Triple(index, score, bubble.width().toLong() * bubble.height())
            }.sortedWith(compareByDescending<Triple<Int, Float, Long>> { it.second }.thenBy { it.third })
            // Equal scores prefer the innermost (smallest) bubble; a plausible
            // match must keep its parent identity instead of becoming unassigned.
            return scored.firstOrNull()?.first
        }

        fun groupEnvelopeAllowed(group: Rect, candidate: Rect, bubbleIndex: Int?): Boolean {
            val union = Rect(
                min(group.left, candidate.left).coerceAtLeast(0),
                min(group.top, candidate.top).coerceAtLeast(0),
                max(group.right, candidate.right).coerceAtMost(bitmap.width),
                max(group.bottom, candidate.bottom).coerceAtMost(bitmap.height)
            )
            val parent = bubbleIndex?.let { detectedBubbles.getOrNull(it) }
            val maxWidth = parent?.width()?.times(1.10f) ?: bitmap.width * 0.35f
            val maxHeight = parent?.height()?.times(1.10f) ?: bitmap.height * 0.25f
            if (union.isEmpty || union.width() > maxWidth || union.height() > maxHeight) return false
            if (parent != null) {
                // The evolving group must remain associated with its original bubble.
                if (overlapFraction(union, parent) < 0.50f) return false
            }
            return true
        }

        val groups = blocks
            .filter { !it.rect.isEmpty && it.text.isNotBlank() }
            .sortedWith(Comparator { a, b -> compareReadingOrder(a, b) })
            .map {
                TextGroup(
                    RectAndText(Rect(it.rect), it.text),
                    assignedBubbleIndex(it.rect),
                    isVerticalCjkColumn(it)
                )
            }
            .toMutableList()

        var index = 0
        while (index < groups.size) {
            val current = groups[index]
            var mergedIntoCurrent: Boolean
            do {
                mergedIntoCurrent = false
                var candidateIndex = index + 1
                while (candidateIndex < groups.size) {
                    val candidate = groups[candidateIndex]
                    // When only one side has a stable balloon identity, use the
                    // assigned sibling's balloon as the parent: a fragment that
                    // clearly sits inside that balloon still belongs to the same
                    // speech bubble and must not stay separate.
                    val effectiveBubbleIndex = current.bubbleIndex ?: candidate.bubbleIndex
                    val sameBubble = when {
                        detectedBubbles.isEmpty() -> true
                        current.bubbleIndex == null || candidate.bubbleIndex == null -> true
                        else -> current.bubbleIndex == candidate.bubbleIndex
                    }
                    val unionAllowed = groupEnvelopeAllowed(
                        current.block.rect,
                        candidate.block.rect,
                        effectiveBubbleIndex
                    )
                    if (sameBubble && unionAllowed && areInSameSpeechBubble(
                            current.block,
                            candidate.block,
                            bitmap,
                            effectiveBubbleIndex?.let { detectedBubbles.getOrNull(it) }
                        )
                    ) {
                        val unionRect = Rect(
                            min(current.block.rect.left, candidate.block.rect.left).coerceAtLeast(0),
                            min(current.block.rect.top, candidate.block.rect.top).coerceAtLeast(0),
                            max(current.block.rect.right, candidate.block.rect.right).coerceAtMost(bitmap.width),
                            max(current.block.rect.bottom, candidate.block.rect.bottom).coerceAtMost(bitmap.height)
                        )
                        val minColumnWidth = min(
                            current.block.rect.width(),
                            candidate.block.rect.width()
                        ).toFloat()
                        val sameColumn = abs(
                            current.block.rect.exactCenterX() - candidate.block.rect.exactCenterX()
                        ) < minColumnWidth * 0.6f
                        val sideBySideColumns = current.isVerticalCjkColumn &&
                            candidate.isVerticalCjkColumn && !sameColumn
                        val rowOverlapY = min(current.block.rect.bottom, candidate.block.rect.bottom) -
                            max(current.block.rect.top, candidate.block.rect.top)
                        val rowMinH = min(current.block.rect.height(), candidate.block.rect.height()).coerceAtLeast(1)
                        val sameHorizontalRow = !sideBySideColumns && rowOverlapY >= rowMinH * 0.45f
                        val currentFirst = when {
                            sideBySideColumns -> current.block.rect.right >= candidate.block.rect.right
                            sameHorizontalRow -> current.block.rect.left <= candidate.block.rect.left
                            else -> current.block.rect.top <= candidate.block.rect.top
                        }
                        current.block = RectAndText(
                            unionRect,
                            joinTextFragments(current.block.text, candidate.block.text, currentFirst)
                        )
                        if (current.bubbleIndex == null && candidate.bubbleIndex != null) {
                            current.bubbleIndex = candidate.bubbleIndex
                        }
                        groups.removeAt(candidateIndex)
                        mergedIntoCurrent = true
                        // Restart from the first remaining group because the enlarged
                        // bounds may now be adjacent to a previously rejected fragment.
                        break
                    }
                    candidateIndex++
                }
            } while (mergedIntoCurrent)
            index++
        }
        return groups.map { it.block }
    }

    fun joinTextFragments(t1: String, t2: String, isFirstBeforeSecond: Boolean): String {
        val first = if (isFirstBeforeSecond) t1.trim() else t2.trim()
        val second = if (isFirstBeforeSecond) t2.trim() else t1.trim()
        if (first.isEmpty()) return second
        if (second.isEmpty()) return first
        if (first.equals(second, ignoreCase = true)) return first
        return if (first.endsWith("-") && first.length > 1 && first[first.length - 2].isLetter()) {
            first.dropLast(1) + second
        } else {
            "$first $second"
        }.replace("\\s+".toRegex(), " ")
    }

    fun areInSameSpeechBubble(
        b1: RectAndText,
        b2: RectAndText,
        bitmap: Bitmap,
        parentBubble: Rect? = null
    ): Boolean {
        if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) return false
        if (b1.text.isBlank() || b2.text.isBlank()) return false

        val imageBounds = Rect(0, 0, bitmap.width, bitmap.height)
        val a = Rect(b1.rect)
        val b = Rect(b2.rect)
        if (a.isEmpty || b.isEmpty || !a.intersect(imageBounds) || !b.intersect(imageBounds)) return false

        val w1 = a.width().toFloat()
        val h1 = a.height().toFloat()
        val w2 = b.width().toFloat()
        val h2 = b.height().toFloat()
        // Compare text scale on the axis shared by the candidate orientation.
        // A narrow punctuation box must not be rejected just because its width
        // is smaller than the height of neighboring horizontal text.
        val horizontalScaleRatio = min(h1, h2) / max(h1, h2)
        val verticalScaleRatio = min(w1, w2) / max(w1, w2)

        val shortSide = min(bitmap.width, bitmap.height).toFloat()
        val scale = max(0.5f, shortSide / 1000f)
        val horizontalMaxGap = max(4f * scale, min(((h1 + h2) / 2f) * 1.45f, 40f * scale))
        val verticalMaxGap = max(4f * scale, min(((w1 + w2) / 2f) * 1.45f, 40f * scale))

        val overlapX = (min(a.right, b.right) - max(a.left, b.left)).toFloat()
        val overlapY = (min(a.bottom, b.bottom) - max(a.top, b.top)).toFloat()
        val gapX = max(0f, -overlapX)
        val gapY = max(0f, -overlapY)
        val validParentBubble = parentBubble?.takeUnless { it.isEmpty }
        if (validParentBubble != null) {
            fun belongsToParent(rect: Rect): Boolean {
                if (validParentBubble.contains(rect.centerX(), rect.centerY())) return true
                val left = max(rect.left, validParentBubble.left)
                val top = max(rect.top, validParentBubble.top)
                val right = min(rect.right, validParentBubble.right)
                val bottom = min(rect.bottom, validParentBubble.bottom)
                val intersection = (right - left).coerceAtLeast(0).toLong() *
                    (bottom - top).coerceAtLeast(0).toLong()
                val area = (rect.width().toLong() * rect.height()).coerceAtLeast(1L)
                return intersection.toFloat() / area >= 0.50f
            }
            if (!belongsToParent(a) || !belongsToParent(b)) return false

            // OCR often returns the upper and lower lines of one speech balloon
            // as separate blocks with a large vertical gap. A stable parent bubble
            // identity is stronger evidence than the generic neighbor-gap heuristic:
            // allow those lines to regroup while keeping the evolving envelope within
            // that same balloon and retaining the divider check for adjacent balloons.
            val unionWidth = max(a.right, b.right) - min(a.left, b.left)
            val unionHeight = max(a.bottom, b.bottom) - min(a.top, b.top)
            if (unionWidth > validParentBubble.width() * 1.10f ||
                unionHeight > validParentBubble.height() * 1.10f
            ) return false

            // İkiz / kardan adam (snowman) balon koruması: Balon belirgin şekilde uzunsa
            // ve iki metin bloğu arasında lob ayrımı / dikey boşluk varsa iki ayrı repliktir.
            val parentH = validParentBubble.height().toFloat()
            val parentW = validParentBubble.width().toFloat()
            val isTallParent = parentH > parentW * 1.30f
            val verticalCenterDist = kotlin.math.abs(a.exactCenterY() - b.exactCenterY())
            val gapY = if (b.top > a.bottom) b.top - a.bottom else if (a.top > b.bottom) a.top - b.bottom else 0
            if (isTallParent && gapY > maxOf(h1, h2) * 1.15f && verticalCenterDist > parentH * 0.38f) {
                return false
            }

            return !hasBalloonDividerBetween(a, b, bitmap, scale)
        }

        val overlapRatioX = max(0f, overlapX) / min(w1, w2)
        val overlapRatioY = max(0f, overlapY) / min(h1, h2)
        val alignedOnRow = overlapRatioY >= 0.35f ||
            abs(a.exactCenterY() - b.exactCenterY()) <= min(h1, h2) * 0.25f
        val alignedOnColumn = overlapRatioX >= 0.35f ||
            abs(a.exactCenterX() - b.exactCenterX()) <= min(w1, w2) * 0.25f

        // Horizontal text fragments share a row; vertical text fragments share a column.
        // This is deliberately symmetric and remains a geometric hint, not proof of a bubble.
        val geometricallyAdjacent = (horizontalScaleRatio >= 0.50f &&
            alignedOnRow && gapX <= horizontalMaxGap) ||
            (verticalScaleRatio >= 0.50f && alignedOnColumn && gapY <= verticalMaxGap)
        if (!geometricallyAdjacent) return false

        // A visible ink-like stroke across the corridor often marks the outline
        // between neighboring balloons. Sample only the gap, not the OCR text.
        return !hasBalloonDividerBetween(a, b, bitmap, scale)
    }

    private fun hasBalloonDividerBetween(a: Rect, b: Rect, bitmap: Bitmap, scale: Float): Boolean {
        val horizontalGap = max(0, max(a.left, b.left) - min(a.right, b.right))
        val verticalGap = max(0, max(a.top, b.top) - min(a.bottom, b.bottom))
        if (horizontalGap == 0 && verticalGap == 0) return false

        val sampleCount = 9
        val extremeCountNeeded = 4
        val lumas = FloatArray(sampleCount)
        val horizontalSeparation = horizontalGap > 0 &&
            (verticalGap == 0 || horizontalGap <= verticalGap)

        if (horizontalSeparation) {
            val x = ((max(a.left, b.left) + min(a.right, b.right)) / 2)
                .coerceIn(0, bitmap.width - 1)
            val overlapTop = max(a.top, b.top)
            val overlapBottom = min(a.bottom, b.bottom)
            val centerY = (a.exactCenterY() + b.exactCenterY()) / 2f
            val halfSpan = if (overlapBottom > overlapTop) {
                (overlapBottom - overlapTop) / 2f
            } else {
                min(a.height(), b.height()) * 0.20f
            }
            for (i in 0 until sampleCount) {
                val fraction = if (sampleCount == 1) 0.5f else i / (sampleCount - 1f)
                val y = (centerY - halfSpan + 2f * halfSpan * fraction)
                    .toInt().coerceIn(0, bitmap.height - 1)
                lumas[i] = pixelLuma(bitmap.getPixel(x, y))
            }
        } else {
            val y = ((max(a.top, b.top) + min(a.bottom, b.bottom)) / 2)
                .coerceIn(0, bitmap.height - 1)
            val overlapLeft = max(a.left, b.left)
            val overlapRight = min(a.right, b.right)
            val centerX = (a.exactCenterX() + b.exactCenterX()) / 2f
            val halfSpan = if (overlapRight > overlapLeft) {
                (overlapRight - overlapLeft) / 2f
            } else {
                min(a.width(), b.width()) * 0.20f
            }
            for (i in 0 until sampleCount) {
                val fraction = if (sampleCount == 1) 0.5f else i / (sampleCount - 1f)
                val x = (centerX - halfSpan + 2f * halfSpan * fraction)
                    .toInt().coerceIn(0, bitmap.width - 1)
                lumas[i] = pixelLuma(bitmap.getPixel(x, y))
            }
        }

        // A divider is a stroke that contrasts with the local background: dark
        // ink on light paper, but light ink inside a dark balloon. Absolute
        // darkness alone made every gap in a dark bubble look like a divider
        // and blocked legitimate merges.
        val sortedLumas = lumas.sortedArray()
        val backgroundIsDark = sortedLumas[sampleCount / 2] <= 96f
        val strokePixels = if (backgroundIsDark) {
            lumas.count { it >= 190f }
        } else {
            lumas.count { it <= 65f }
        }
        val minGapForDivider = max(2f, 1.5f * scale)
        return (horizontalSeparation && horizontalGap >= minGapForDivider.toInt() && strokePixels >= extremeCountNeeded) ||
            (!horizontalSeparation && verticalGap >= minGapForDivider.toInt() && strokePixels >= extremeCountNeeded)
    }

    private fun pixelLuma(pixel: Int): Float =
        Color.red(pixel) * 0.299f + Color.green(pixel) * 0.587f + Color.blue(pixel) * 0.114f

    fun resolveCollidingBlocks(blocks: List<RectAndText>): List<RectAndText> {
        if (blocks.size <= 1) return blocks
        val sorted = blocks.sortedByDescending { it.rect.width().toLong() * it.rect.height().toLong() }.toMutableList()
        val accepted = mutableListOf<RectAndText>()

        fun textQuality(text: String): Int =
            text.count { it.isLetter() } * 2 +
                text.count { it.isWhitespace() } -
                text.count { it.isDigit() } * 3 -
                text.count { it == '\uFFFD' } * 5

        for (candidate in sorted) {
            val candText = candidate.text.trim()
            var mergedWithExisting = false
            for (i in accepted.indices) {
                val existing = accepted[i]
                val existText = existing.text.trim()
                val interLeft = max(existing.rect.left, candidate.rect.left)
                val interTop = max(existing.rect.top, candidate.rect.top)
                val interRight = min(existing.rect.right, candidate.rect.right)
                val interBottom = min(existing.rect.bottom, candidate.rect.bottom)
                val interW = max(0, interRight - interLeft)
                val interH = max(0, interBottom - interTop)
                val interArea = interW.toLong() * interH.toLong()
                val candArea = candidate.rect.width().toLong() * candidate.rect.height().toLong()
                val existArea = existing.rect.width().toLong() * existing.rect.height().toLong()
                val unionArea = candArea + existArea - interArea
                val iou = if (unionArea > 0) interArea.toFloat() / unionArea else 0f
                val gapX = max(0, max(existing.rect.left, candidate.rect.left) - min(existing.rect.right, candidate.rect.right))
                val gapY = max(0, max(existing.rect.top, candidate.rect.top) - min(existing.rect.bottom, candidate.rect.bottom))
                val closeCenters = abs(existing.rect.exactCenterX() - candidate.rect.exactCenterX()) <=
                    max(existing.rect.width(), candidate.rect.width()) * 0.75f &&
                    abs(existing.rect.exactCenterY() - candidate.rect.exactCenterY()) <=
                    max(existing.rect.height(), candidate.rect.height()) * 0.75f
                val closeBoxes = interArea > 0 ||
                    (closeCenters && gapX <= max(8, min(existing.rect.width(), candidate.rect.width()) / 2) &&
                        gapY <= max(8, min(existing.rect.height(), candidate.rect.height()) / 2))
                val hasUsefulText = min(candText.length, existText.length) >= 3
                val textMatch = closeBoxes && hasUsefulText && (
                    candText.equals(existText, ignoreCase = true) ||
                        (candText.length > 3 && existText.contains(candText, ignoreCase = true)) ||
                        (existText.length > 3 && candText.contains(existText, ignoreCase = true))
                    )

                if (textMatch || iou >= 0.75f) {
                    val mergedRect = Rect(
                        min(existing.rect.left, candidate.rect.left),
                        min(existing.rect.top, candidate.rect.top),
                        max(existing.rect.right, candidate.rect.right),
                        max(existing.rect.bottom, candidate.rect.bottom)
                    )
                    val mergedText = when {
                        textMatch && candText.length <= existText.length -> existText
                        textMatch -> candText
                        // Strongly overlapping boxes are duplicate OCR hypotheses, not
                        // adjacent fragments. Keep the more readable hypothesis instead
                        // of concatenating both and duplicating the same words.
                        textQuality(candText) > textQuality(existText) -> candText
                        else -> existText
                    }
                    accepted[i] = RectAndText(mergedRect, mergedText)
                    mergedWithExisting = true
                    break
                }
            }
            if (!mergedWithExisting) {
                accepted.add(candidate)
            }
        }
        return accepted
    }

    fun analyzeBubble(bitmap: Bitmap, rect: Rect): BubbleAnalysis {
        return try {
            val width = bitmap.width
            val height = bitmap.height
            if (width <= 0 || height <= 0 || rect.width() <= 0 || rect.height() <= 0) {
                return BubbleAnalysis(isBubble = true, isDarkBubble = false)
            }
            val padX = (rect.width() * 0.15f).toInt().coerceIn(4, 25)
            val padY = (rect.height() * 0.15f).toInt().coerceIn(4, 25)
            val left = (rect.left - padX).coerceIn(0, width - 1)
            val top = (rect.top - padY).coerceIn(0, height - 1)
            val right = (rect.right + padX).coerceIn(0, width - 1)
            val bottom = (rect.bottom + padY).coerceIn(0, height - 1)

            // Single bulk JNI pixel read for the entire padded region (10-50x faster than ~650 getPixel calls)
            val roiW = (right - left + 1).coerceAtLeast(1)
            val roiH = (bottom - top + 1).coerceAtLeast(1)
            val roiPixels = IntArray(roiW * roiH)
            bitmap.getPixels(roiPixels, 0, roiW, left, top, roiW, roiH)
            fun fastPx(x: Int, y: Int): Int = roiPixels[(y - top) * roiW + (x - left)]

            val stepX = max(1, (right - left) / 16)
            val stepY = max(1, (bottom - top) / 16)
            val outerCap = ((right - left) / stepX + 2) * ((bottom - top) / stepY + 2)
            val sampledLumsArr = FloatArray(outerCap)
            var sampledCount = 0
            for (y in top..bottom step stepY) {
                for (x in left..right step stepX) {
                    sampledLumsArr[sampledCount++] = pixelLuma(fastPx(x, y))
                }
            }
            if (sampledCount == 0) {
                return BubbleAnalysis(isBubble = true, isDarkBubble = false)
            }
            val sampledLums = sampledLumsArr.copyOf(sampledCount).apply { sort() }

            val innerLeft = rect.left.coerceIn(left, right)
            val innerTop = rect.top.coerceIn(top, bottom)
            val innerRight = (rect.right - 1).coerceIn(innerLeft, right)
            val innerBottom = (rect.bottom - 1).coerceIn(innerTop, bottom)
            val innerStepX = max(1, (innerRight - innerLeft) / 16)
            val innerStepY = max(1, (innerBottom - innerTop) / 16)
            val innerCap = ((innerRight - innerLeft) / innerStepX + 2) * ((innerBottom - innerTop) / innerStepY + 2)
            val innerLumsArr = FloatArray(innerCap)
            var innerCount = 0
            for (y in innerTop..innerBottom step innerStepY) {
                for (x in innerLeft..innerRight step innerStepX) {
                    innerLumsArr[innerCount++] = pixelLuma(fastPx(x, y))
                }
            }
            val innerLums = innerLumsArr.copyOf(innerCount).apply { sort() }

            var borderSamples = 0
            var nonWhiteBorderSamples = 0
            val bStepX = max(1, (innerRight - innerLeft) / 16)
            val bStepY = max(1, (innerBottom - innerTop) / 16)
            for (x in innerLeft..innerRight step bStepX) {
                if (pixelLuma(fastPx(x, innerTop)) < 195f) nonWhiteBorderSamples++
                borderSamples++
                if (innerBottom > innerTop) {
                    if (pixelLuma(fastPx(x, innerBottom)) < 195f) nonWhiteBorderSamples++
                    borderSamples++
                }
            }
            for (y in innerTop..innerBottom step bStepY) {
                if (pixelLuma(fastPx(innerLeft, y)) < 195f) nonWhiteBorderSamples++
                borderSamples++
                if (innerRight > innerLeft) {
                    if (pixelLuma(fastPx(innerRight, y)) < 195f) nonWhiteBorderSamples++
                    borderSamples++
                }
            }
            val nonWhiteBorderFraction = if (borderSamples > 0) {
                nonWhiteBorderSamples.toFloat() / borderSamples
            } else 0f

            val bgStartIndex = (sampledLums.size * 0.35f).toInt().coerceIn(0, sampledLums.size - 1)
            val medianLum = sampledLums[sampledLums.size / 2]
            val darkBackgroundLikely = if (innerLums.isNotEmpty()) {
                innerLums[innerLums.size / 2] < 85f
            } else {
                medianLum < 75f
            }
            val coloredLightTextLikely = if (innerLums.isNotEmpty()) {
                val innerP05 = innerLums[((innerLums.size - 1) * 5) / 100]
                val innerMedian = innerLums[innerLums.size / 2]
                val innerP95 = innerLums[((innerLums.size - 1) * 95) / 100]
                val hasStrongDarkInk = innerP05 < 55f && (innerMedian - innerP05) >= 60f
                !hasStrongDarkInk &&
                    innerMedian < 175f && innerP95 >= 205f &&
                    (innerP95 - innerMedian) >= 42f &&
                    nonWhiteBorderFraction >= 0.45f
            } else false

            val bgEndIndex = (sampledLums.size * 0.65f).toInt().coerceIn(1, sampledLums.size)
            // Use the darker population for dark/colored-with-white-text balloons so
            // white lettering does not dominate the background estimate.
            val avgFrom = if (darkBackgroundLikely || coloredLightTextLikely) 0 else bgStartIndex
            val avgTo = if (darkBackgroundLikely || coloredLightTextLikely) bgEndIndex else sampledLums.size
            var bgSum = 0.0
            for (idx in avgFrom until avgTo) bgSum += sampledLums[idx]
            val avgBgLum = (bgSum / (avgTo - avgFrom).coerceAtLeast(1)).toFloat()
            val isDark = avgBgLum < 75f || coloredLightTextLikely
            // Keep a small gray ambiguity band (75..85) between light and dark fills.
            val isBubble = avgBgLum >= 85f || isDark
            BubbleAnalysis(isBubble = isBubble, isDarkBubble = isDark)
        } catch (_: Exception) {
            BubbleAnalysis(isBubble = true, isDarkBubble = false)
        }
    }

    fun refineBubbleBounds(bitmap: Bitmap, textRect: Rect, isDark: Boolean = false): Rect {
        if (bitmap.isRecycled || textRect.width() <= 0 || textRect.height() <= 0) return textRect
        val width = bitmap.width
        val height = bitmap.height
        val scanHorizonX = maxOf(textRect.width() * 1.5f, textRect.height() * 0.65f, 60f)
        val scanHorizonY = maxOf(textRect.height() * 1.2f, textRect.width() * 0.65f, 60f)
        val maxExpandX = scanHorizonX.toInt().coerceIn(6, max(6, width))
        val maxExpandY = scanHorizonY.toInt().coerceIn(6, max(6, height))

        val perimeterLums = ArrayList<Float>(16)
        val pLeft = textRect.left.coerceIn(0, width - 1)
        val pRight = (textRect.right - 1).coerceIn(pLeft, width - 1)
        val pTop = textRect.top.coerceIn(0, height - 1)
        val pBottom = (textRect.bottom - 1).coerceIn(pTop, height - 1)
        val pStepX = max(1, (pRight - pLeft) / 4)
        val pStepY = max(1, (pBottom - pTop) / 4)
        for (x in pLeft..pRight step pStepX) {
            perimeterLums.add(pixelLuma(bitmap.getPixel(x, pTop)))
            perimeterLums.add(pixelLuma(bitmap.getPixel(x, pBottom)))
        }
        for (y in pTop..pBottom step pStepY) {
            perimeterLums.add(pixelLuma(bitmap.getPixel(pLeft, y)))
            perimeterLums.add(pixelLuma(bitmap.getPixel(pRight, y)))
        }
        perimeterLums.sort()
        val localBgLum = if (perimeterLums.isNotEmpty()) perimeterLums[perimeterLums.size / 2] else 255f
        val isColoredDarkTextBubble = isDark && localBgLum in 80f..198f

        fun isBorderPixel(px: Int): Boolean {
            val lum = (Color.red(px) * 0.299 + Color.green(px) * 0.587 + Color.blue(px) * 0.114)
            return when {
                isColoredDarkTextBubble -> abs(lum.toFloat() - localBgLum) > 45f
                isDark -> lum > 140
                else -> lum < 100
            }
        }

        val centerY = (textRect.top + textRect.bottom) / 2
        val centerX = (textRect.left + textRect.right) / 2

        var foundBorderLeft = false
        var expLeft = textRect.left
        for (d in 1..maxExpandX) {
            val x = textRect.left - d
            if (x <= 1) break
            val p1 = bitmap.getPixel(x, (textRect.top + centerY) / 2)
            val p2 = bitmap.getPixel(x, centerY)
            val p3 = bitmap.getPixel(x, (textRect.bottom + centerY) / 2)
            val hits = (if (isBorderPixel(p1)) 1 else 0) + (if (isBorderPixel(p2)) 1 else 0) + (if (isBorderPixel(p3)) 1 else 0)
            if (hits >= 2 || (isBorderPixel(p2) && x > 1 && isBorderPixel(bitmap.getPixel(x - 1, centerY)))) {
                foundBorderLeft = true
                break
            }
            expLeft = x
        }

        var foundBorderRight = false
        var expRight = textRect.right
        for (d in 1..maxExpandX) {
            val x = textRect.right + d
            if (x >= width - 2) break
            val p1 = bitmap.getPixel(x, (textRect.top + centerY) / 2)
            val p2 = bitmap.getPixel(x, centerY)
            val p3 = bitmap.getPixel(x, (textRect.bottom + centerY) / 2)
            val hits = (if (isBorderPixel(p1)) 1 else 0) + (if (isBorderPixel(p2)) 1 else 0) + (if (isBorderPixel(p3)) 1 else 0)
            if (hits >= 2 || (isBorderPixel(p2) && x < width - 2 && isBorderPixel(bitmap.getPixel(x + 1, centerY)))) {
                foundBorderRight = true
                break
            }
            expRight = x
        }

        var foundBorderTop = false
        var expTop = textRect.top
        for (d in 1..maxExpandY) {
            val y = textRect.top - d
            if (y <= 1) break
            val p1 = bitmap.getPixel((textRect.left + centerX) / 2, y)
            val p2 = bitmap.getPixel(centerX, y)
            val p3 = bitmap.getPixel((textRect.right + centerX) / 2, y)
            val hits = (if (isBorderPixel(p1)) 1 else 0) + (if (isBorderPixel(p2)) 1 else 0) + (if (isBorderPixel(p3)) 1 else 0)
            if (hits >= 2 || (isBorderPixel(p2) && y > 1 && isBorderPixel(bitmap.getPixel(centerX, y - 1)))) {
                foundBorderTop = true
                break
            }
            expTop = y
        }

        var foundBorderBottom = false
        var expBottom = textRect.bottom
        for (d in 1..maxExpandY) {
            val y = textRect.bottom + d
            if (y >= height - 2) break
            val p1 = bitmap.getPixel((textRect.left + centerX) / 2, y)
            val p2 = bitmap.getPixel(centerX, y)
            val p3 = bitmap.getPixel((textRect.right + centerX) / 2, y)
            val hits = (if (isBorderPixel(p1)) 1 else 0) + (if (isBorderPixel(p2)) 1 else 0) + (if (isBorderPixel(p3)) 1 else 0)
            if (hits >= 2 || (isBorderPixel(p2) && y < height - 2 && isBorderPixel(bitmap.getPixel(centerX, y + 1)))) {
                foundBorderBottom = true
                break
            }
            expBottom = y
        }

        val bordersFoundCount = (if (foundBorderLeft) 1 else 0) + (if (foundBorderRight) 1 else 0) +
                (if (foundBorderTop) 1 else 0) + (if (foundBorderBottom) 1 else 0)
        if (bordersFoundCount < 2) {
            val fallbackPadX = (textRect.width() * 0.12f).toInt().coerceIn(4, maxExpandX)
            val fallbackPadY = (textRect.height() * 0.12f).toInt().coerceIn(4, maxExpandY)
            return Rect(
                if (foundBorderLeft) expLeft else (textRect.left - fallbackPadX).coerceAtLeast(0),
                if (foundBorderTop) expTop else (textRect.top - fallbackPadY).coerceAtLeast(0),
                if (foundBorderRight) expRight else (textRect.right + fallbackPadX).coerceAtMost(width),
                if (foundBorderBottom) expBottom else (textRect.bottom + fallbackPadY).coerceAtMost(height)
            )
        }

        val finalLeft = if (foundBorderLeft) expLeft else textRect.left
        val finalRight = if (foundBorderRight) expRight else textRect.right
        val finalTop = if (foundBorderTop) expTop else textRect.top
        val finalBottom = if (foundBorderBottom) expBottom else textRect.bottom

        val safeLeft = (finalLeft + 2).coerceAtMost(textRect.left)
        val safeRight = (finalRight - 2).coerceAtLeast(textRect.right)
        val safeTop = (finalTop + 2).coerceAtMost(textRect.top)
        val safeBottom = (finalBottom - 2).coerceAtLeast(textRect.bottom)

        return Rect(safeLeft, safeTop, safeRight, safeBottom)
    }

    data class MaskedTextResult(
        val bitmap: Bitmap,
        val paintedRects: List<Rect>,
        val skippedAuxBoxes: List<Rect>
    )

    private fun textReachOf(block: TextBlockObj): RectF {
        // Layout boxes may be wider than the safe oval to preserve anchor text.
        // Use the draw-time-safe part for mask reach so masking cannot spill.
        val safeLayout = if (block.isBubble) {
            BubbleLayoutGeometry.clampToSafeOval(block.layoutBox, block.bubbleBox)
                ?: block.layoutBox
        } else {
            block.layoutBox
        }
        val reach = Rect(block.boundingBox).apply { union(safeLayout) }
        val reachPadX = max(18f, reach.width() * 0.15f)
        val reachPadY = max(14f, reach.height() * 0.15f)
        return RectF(
            reach.left - reachPadX,
            reach.top - reachPadY,
            reach.right + reachPadX,
            reach.bottom + reachPadY
        )
    }

    fun maskOriginalTextOnBitmap(
        sourceBitmap: Bitmap,
        blocks: List<TextBlockObj>,
        auxBoxes: List<Rect> = emptyList(),
        protectedBlocks: List<TextBlockObj> = emptyList()
    ): MaskedTextResult {
        if (blocks.isEmpty() || sourceBitmap.isRecycled) {
            return MaskedTextResult(sourceBitmap, emptyList(), emptyList())
        }
        val resultBitmap = try {
            sourceBitmap.copy(Bitmap.Config.ARGB_8888, true)
        } catch (t: Throwable) {
            return MaskedTextResult(sourceBitmap, emptyList(), emptyList())
        }
        val paintedRects = mutableListOf<Rect>()
        val skippedAuxBoxes = mutableListOf<Rect>()
        val canvas = Canvas(resultBitmap)

        // First pass: inpaint non-bubble free-text blocks AND contourless text sitting directly
        // over detailed/colored artwork (where analyzeBubble fell back to isBubble=true with no
        // real speech-bubble border) using manga-specific AOTGenerator ONNX (~21.7 MB).
        val protectedRawRects = protectedBlocks.map { it.boundingBox }
        // Fast 0ms routing: MangaViewModel already marks bubble-less artwork text as isBubble=false.
        // Avoid redundant BubbleContourExtractor BFS/EDT passes on speech bubbles!
        val freeTextBlocks = blocks.filter { blk ->
            if (blk.boundingBox.isEmpty) return@filter false
            val isBubbleless = !blk.isBubble || (blk.bubbleBox == blk.boundingBox && blk.contourProfile?.isUsable != true)
            if (isBubbleless) return@filter true
            // Route colored / semi-transparent light speech bubbles (e.g. pastel lavender/pink
            // webtoon ovals over striped backgrounds) to thin glyph-stroke AOT inpainting so
            // bubble borders, hair, and translucent stripes stay 100% intact.
            if (!blk.isDarkBubble) {
                val sampledTint = blk.backgroundColor ?: sampleSpeechBubbleColor(sourceBitmap, blk.boundingBox, false)
                isColoredOrGradientRegion(
                    bitmap = sourceBitmap,
                    maskRect = RectF(blk.boundingBox),
                    maskColor = sampledTint,
                    isDarkBubble = false
                )
            } else {
                false
            }
        }
        val aotHandledBlocks = mutableSetOf<TextBlockObj>()
        if (freeTextBlocks.isNotEmpty() && aotInpainterEngine.isAvailable()) {
            val aotRegions = freeTextBlocks.map { it.boundingBox }
            val inpaintedClusters = aotInpainterEngine.inpaintInPlace(
                targetBitmap = resultBitmap,
                regions = aotRegions,
                protectedRects = protectedRawRects
            )
            if (inpaintedClusters.isNotEmpty()) {
                paintedRects.addAll(inpaintedClusters)
                for (fb in freeTextBlocks) {
                    if (inpaintedClusters.any { Rect.intersects(it, fb.boundingBox) }) {
                        aotHandledBlocks.add(fb)
                    }
                }
            }
        }

        for (block in blocks) {
            if (block in aotHandledBlocks) continue
            val textRect = block.boundingBox
            val bubbleBox = block.bubbleBox
            val isBubbleBlock = block.isBubble
            if (!isBubbleBlock && block.backgroundColor == null) continue
            val maskColor = if (block.backgroundColor != null) {
                val c = block.backgroundColor
                val cr = Color.red(c)
                val cg = Color.green(c)
                val cb = Color.blue(c)
                val lum = (cr * 0.299 + cg * 0.587 + cb * 0.114)
                val chroma = max(cr, max(cg, cb)) - min(cr, min(cg, cb))
                when {
                    lum > 236 && chroma <= 10 -> Color.WHITE
                    else -> c
                }
            } else if (block.isDarkBubble) {
                Color.rgb(18, 18, 18)
            } else {
                Color.WHITE
            }
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = maskColor
                style = Paint.Style.FILL
            }
            val padX = max(18f, textRect.width() * 0.15f)
            val padY = max(14f, textRect.height() * 0.15f)

            // An unchanged bubbleBox is the TextBlockObj default/fallback, not a
            // reliable speech-bubble boundary. In that case, allow the mask padding
            // to extend beyond the OCR rectangle while staying inside the bitmap.
            val hasDistinctBubbleBounds = isBubbleBlock && bubbleBox != textRect
            val minX = if (hasDistinctBubbleBounds) max(bubbleBox.left.toFloat() + 4f, 0f) else 0f
            val maxX = if (hasDistinctBubbleBounds) {
                min(bubbleBox.right.toFloat() - 4f, sourceBitmap.width.toFloat())
            } else sourceBitmap.width.toFloat()
            val minY = if (hasDistinctBubbleBounds) max(bubbleBox.top.toFloat() + 4f, 0f) else 0f
            val maxY = if (hasDistinctBubbleBounds) {
                min(bubbleBox.bottom.toFloat() - 4f, sourceBitmap.height.toFloat())
            } else sourceBitmap.height.toFloat()

            val leftBound = min(minX, textRect.left.toFloat())
            val rightBound = max(maxX, textRect.right.toFloat())
            val topBound = min(minY, textRect.top.toFloat())
            val bottomBound = max(maxY, textRect.bottom.toFloat())

            val maskLeft = max(leftBound, textRect.left.toFloat() - padX)
            val maskRight = min(rightBound, textRect.right.toFloat() + padX)
            val maskTop = max(topBound, textRect.top.toFloat() - padY)
            val maskBottom = min(bottomBound, textRect.bottom.toFloat() + padY)

            // Komşu ve korumalı metin alanları ana maskeden önce hesaplanır;
            // aksi halde geniş bir maske henüz çizilmemiş komşu yazıyı kapatır.
            val otherTextReaches = (blocks + protectedBlocks)
                .filter { it !== block }
                .map { textReachOf(it) }
            val protectedReaches = protectedBlocks
                .filter { it !== block }
                .map { textReachOf(it) }

            if (maskRight > maskLeft && maskBottom > maskTop) {
                val maskRect = RectF(maskLeft, maskTop, maskRight, maskBottom)
                // Bitişik balonlarda maskeyi tamamen iptal edip orijinal İngilizce yazıyı bırakmak
                // yerine önce komşunun gerçek metin sınırından güvenli şekilde kırp.
                val protectedRawBoxes = protectedBlocks
                    .filter { it !== block }
                    .map { RectF(it.boundingBox) }
                for (nb in protectedRawBoxes) {
                    val inter = RectF()
                    if (!inter.setIntersect(maskRect, nb)) continue
                    val ownRect = RectF(textRect)
                    if (RectF.intersects(ownRect, nb)) continue
                    val dx = maskRect.centerX() - nb.centerX()
                    val dy = maskRect.centerY() - nb.centerY()
                    if (abs(dx) >= abs(dy)) {
                        if (dx < 0f && nb.left - 2f > ownRect.left + 4f) {
                            maskRect.right = min(maskRect.right, nb.left - 2f)
                        } else if (dx >= 0f && nb.right + 2f < ownRect.right - 4f) {
                            maskRect.left = max(maskRect.left, nb.right + 2f)
                        }
                    } else {
                        if (dy < 0f && nb.top - 2f > ownRect.top + 4f) {
                            maskRect.bottom = min(maskRect.bottom, nb.top - 2f)
                        } else if (dy >= 0f && nb.bottom + 2f < ownRect.bottom - 4f) {
                            maskRect.top = max(maskRect.top, nb.bottom + 2f)
                        }
                    }
                }
                val maskArea = (maskRect.width() * maskRect.height()).coerceAtLeast(1f)
                val coversText = maskRect.width() <= 2f || maskRect.height() <= 2f ||
                    protectedRawBoxes.any { other ->
                        val inter = RectF()
                        if (!inter.setIntersect(maskRect, other)) return@any false
                        val interArea = inter.width() * inter.height()
                        val otherArea = (other.width() * other.height()).coerceAtLeast(1f)
                        interArea > maskArea * 0.30f || interArea > otherArea * 0.35f
                    }
                if (!coversText) {
                    val useGradientMask = isColoredOrGradientRegion(
                        bitmap = sourceBitmap,
                        maskRect = maskRect,
                        maskColor = maskColor,
                        isDarkBubble = block.isDarkBubble
                    )
                    var contourPainted = false
                    var contourCoversTextRect = false
                    // For real speech bubbles, paint the EDT-extracted safe interior polygon first
                    // so stray edge glyphs (e.g. "NED", "EEL LIKE" extending outside the OCR box)
                    // are cleanly erased without touching the inked bubble border.
                    if (hasDistinctBubbleBounds) {
                        val existingInsetContour = block.contourProfile?.takeIf { it.isUsable }?.let { raw ->
                            val rows = raw.rowCount
                            val inL = FloatArray(rows) { 1f }
                            val inR = FloatArray(rows) { 0f }
                            var valid = 0
                            for (r in 0 until rows) {
                                val lf = raw.rowLeftFractions[r]
                                val rf = raw.rowRightFractions[r]
                                val span = rf - lf
                                if (span > 0.20f) {
                                    val inset = (span * 0.07f).coerceIn(0.03f, 0.10f)
                                    inL[r] = (lf + inset).coerceIn(0f, 1f)
                                    inR[r] = (rf - inset).coerceIn(0f, 1f)
                                    if (inR[r] > inL[r]) valid++
                                }
                            }
                            if (valid >= 4) {
                                ContourScanlineProfile(inL, inR, raw.opticalCenterX, raw.opticalCenterY).takeIf { it.isUsable }
                            } else {
                                null
                            }
                        }
                        val cleanContour = existingInsetContour ?: BubbleContourExtractor.extractFromBitmap(
                            bitmap = sourceBitmap,
                            bubbleBox = bubbleBox,
                            anchorBox = textRect,
                            pageOriginalWidth = sourceBitmap.width.toFloat(),
                            pageOriginalHeight = sourceBitmap.height.toFloat(),
                            isDarkBubble = block.isDarkBubble,
                            marginScale = 0.22f
                        )
                        val clampedBubble = Rect(
                            bubbleBox.left.coerceIn(0, (sourceBitmap.width - 1).coerceAtLeast(0)),
                            bubbleBox.top.coerceIn(0, (sourceBitmap.height - 1).coerceAtLeast(0)),
                            bubbleBox.right.coerceIn(1, sourceBitmap.width.coerceAtLeast(1)),
                            bubbleBox.bottom.coerceIn(1, sourceBitmap.height.coerceAtLeast(1))
                        )
                        if (cleanContour != null && cleanContour.isUsable && !clampedBubble.isEmpty) {
                            val bW = clampedBubble.width().toFloat()
                            val bH = clampedBubble.height().toFloat()
                            val rowCountF = cleanContour.rowCount.toFloat()
                            val firstR = cleanContour.firstValidRow
                            val lastR = cleanContour.lastValidRow
                            val contourBounds = RectF(
                                clampedBubble.left + (firstR..lastR).minOf { cleanContour.rowLeftFractions[it] } * bW,
                                clampedBubble.top + (firstR / rowCountF) * bH,
                                clampedBubble.left + (firstR..lastR).maxOf { cleanContour.rowRightFractions[it] } * bW,
                                clampedBubble.top + ((lastR + 1) / rowCountF) * bH
                            )
                            val contourArea = (contourBounds.width() * contourBounds.height()).coerceAtLeast(1f)
                            val contourCoversNeighbor = (protectedReaches + otherTextReaches).any { other ->
                                val inter = RectF()
                                if (!inter.setIntersect(contourBounds, other)) return@any false
                                val interArea = inter.width() * inter.height()
                                val otherArea = (other.width() * other.height()).coerceAtLeast(1f)
                                interArea > contourArea * 0.20f || interArea > otherArea * 0.25f
                            }
                            if (!contourCoversNeighbor) {
                                val contourPath = Path()
                                val topY = clampedBubble.top + (firstR / rowCountF) * bH
                                val bottomY = clampedBubble.top + ((lastR + 1) / rowCountF) * bH
                                contourPath.moveTo(clampedBubble.left + cleanContour.rowLeftFractions[firstR] * bW, topY)
                                contourPath.lineTo(clampedBubble.left + cleanContour.rowRightFractions[firstR] * bW, topY)
                                for (r in firstR..lastR) {
                                    val y = clampedBubble.top + ((r + 0.5f) / rowCountF) * bH
                                    contourPath.lineTo(clampedBubble.left + cleanContour.rowRightFractions[r] * bW, y)
                                }
                                contourPath.lineTo(clampedBubble.left + cleanContour.rowRightFractions[lastR] * bW, bottomY)
                                contourPath.lineTo(clampedBubble.left + cleanContour.rowLeftFractions[lastR] * bW, bottomY)
                                for (r in lastR downTo firstR) {
                                    val y = clampedBubble.top + ((r + 0.5f) / rowCountF) * bH
                                    contourPath.lineTo(clampedBubble.left + cleanContour.rowLeftFractions[r] * bW, y)
                                }
                                contourPath.close()
                                val thisBubbleArea = (clampedBubble.width().toLong() * clampedBubble.height().toLong()).coerceAtLeast(1L)
                                val nestedSmallBubbles = blocks.filter { other ->
                                    if (other === block || !other.isBubble) return@filter false
                                    val ob = other.bubbleBox
                                    val oArea = (ob.width().toLong() * ob.height().toLong()).coerceAtLeast(1L)
                                    oArea < thisBubbleArea * 0.70f && Rect.intersects(clampedBubble, ob)
                                }
                                val clipSave = if (nestedSmallBubbles.isNotEmpty()) {
                                    canvas.save().also {
                                        for (nb in nestedSmallBubbles) {
                                            val r = RectF(nb.bubbleBox)
                                            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                                                canvas.clipOutRect(r)
                                            }
                                        }
                                    }
                                } else -1
                                if (useGradientMask) {
                                    paintGradientMatchedInterior(
                                        canvas = canvas,
                                        sourceBitmap = sourceBitmap,
                                        maskRect = contourBounds,
                                        bubbleBox = clampedBubble,
                                        isDarkBubble = block.isDarkBubble,
                                        fallbackColor = maskColor,
                                        contourPath = contourPath
                                    )
                                } else {
                                    val featheredPaint = Paint(paint).apply {
                                        maskFilter = BlurMaskFilter(1.5f, BlurMaskFilter.Blur.NORMAL)
                                    }
                                    canvas.drawPath(contourPath, featheredPaint)
                                }
                                if (clipSave >= 0) {
                                    canvas.restoreToCount(clipSave)
                                }
                                contourPainted = true
                                val textF = RectF(textRect)
                                val textArea = (textF.width() * textF.height()).coerceAtLeast(1f)
                                val rowH = bH / rowCountF
                                var coveredArea = 0f
                                var allRowsCoverWidth = true
                                var hitAnyRow = false
                                for (r in firstR..lastR) {
                                    val rTop = clampedBubble.top + r * rowH
                                    val rBot = rTop + rowH
                                    val ovTop = max(textF.top, rTop)
                                    val ovBot = min(textF.bottom, rBot)
                                    if (ovBot <= ovTop) continue
                                    hitAnyRow = true
                                    val rL = clampedBubble.left + cleanContour.rowLeftFractions[r] * bW
                                    val rR = clampedBubble.left + cleanContour.rowRightFractions[r] * bW
                                    val ovL = max(textF.left, rL)
                                    val ovR = min(textF.right, rR)
                                    if (ovR > ovL) coveredArea += (ovR - ovL) * (ovBot - ovTop)
                                    if (rL > textF.left + 2f || rR < textF.right - 2f) allRowsCoverWidth = false
                                }
                                val vertCovered = textF.top >= contourBounds.top - 1f && textF.bottom <= contourBounds.bottom + 1f
                                contourCoversTextRect = hitAnyRow && vertCovered && allRowsCoverWidth
                                val paintedContourRect = Rect()
                                contourBounds.round(paintedContourRect)
                                paintedRects.add(paintedContourRect)
                            }
                        }
                    }
                    // If no contour was painted OR the EDT contour pinched inward and left
                    // edge glyphs of textRect uncovered, also paint the clamped interior patch.
                    if (!contourPainted || !contourCoversTextRect) {
                        val safeMaskRect = RectF(maskRect)
                        val validMaskRect = if (hasDistinctBubbleBounds) {
                            val innerBox = RectF(
                                min(bubbleBox.left + 4f, textRect.left.toFloat()).coerceAtLeast(0f),
                                min(bubbleBox.top + 4f, textRect.top.toFloat()).coerceAtLeast(0f),
                                max(bubbleBox.right - 4f, textRect.right.toFloat()).coerceAtMost(sourceBitmap.width.toFloat()),
                                max(bubbleBox.bottom - 4f, textRect.bottom.toFloat()).coerceAtMost(sourceBitmap.height.toFloat())
                            )
                            innerBox.width() > 0f && innerBox.height() > 0f && safeMaskRect.intersect(innerBox)
                        } else {
                            true
                        }
                        if (validMaskRect && safeMaskRect.width() > 0f && safeMaskRect.height() > 0f) {
                            val isRectBubble = block.contourProfile?.isRectangularLike == true || !hasDistinctBubbleBounds
                            if (useGradientMask) {
                                paintGradientMatchedInterior(
                                    canvas = canvas,
                                    sourceBitmap = sourceBitmap,
                                    maskRect = safeMaskRect,
                                    bubbleBox = if (hasDistinctBubbleBounds) bubbleBox else Rect(),
                                    isDarkBubble = block.isDarkBubble,
                                    fallbackColor = maskColor,
                                    isRectBubble = isRectBubble
                                )
                            } else {
                                if (isRectBubble) {
                                    val cornerRadius = (min(safeMaskRect.width(), safeMaskRect.height()) * 0.18f).coerceIn(2f, 10f)
                                    canvas.drawRoundRect(safeMaskRect, cornerRadius, cornerRadius, paint)
                                } else {
                                    canvas.drawOval(safeMaskRect, paint)
                                }
                            }
                            val paintedRect = Rect()
                            safeMaskRect.round(paintedRect)
                            paintedRects.add(paintedRect)
                        }
                    }
                }
            }

            // Balon kutusu balonun tamamını kapsamıyorsa balon içinde kalan
            // orijinal harf parçaları (ör. büyük stilize kelimelerin kesilen
            // sonları) ekranda kalıyordu. Metnin çevresine ya da balona değen
            // ham text_free aday kutularını da temizleyerek bunları kaldır.
            if (isBubbleBlock && auxBoxes.isNotEmpty()) {
                val textReach = RectF(
                    textRect.left - padX,
                    textRect.top - padY,
                    textRect.right + padX,
                    textRect.bottom + padY
                )
                val safeAuxBubbleClip = if (hasDistinctBubbleBounds) {
                    RectF(
                        (bubbleBox.left + 3f).coerceAtLeast(0f),
                        (bubbleBox.top + 3f).coerceAtLeast(0f),
                        (bubbleBox.right - 3f).coerceAtMost(sourceBitmap.width.toFloat()),
                        (bubbleBox.bottom - 3f).coerceAtMost(sourceBitmap.height.toFloat())
                    )
                } else {
                    null
                }
                val auxUseGradient = isColoredOrGradientRegion(
                    bitmap = sourceBitmap,
                    maskRect = RectF(textRect),
                    maskColor = maskColor,
                    isDarkBubble = block.isDarkBubble
                )
                // Komşu balonların yazı alanları: bir aux kutusu bunların
                // üstüne taşıyorsa maskeleme atlanır, aksi halde opak zemin
                // komşu balonun yazısını kapatır. Çevirisi başarısız blokların
                // orijinal metni görünür kalacağı için bu alanlar ayrıca korunur.
                for (aux in auxBoxes) {
                    if (aux.isEmpty) continue
                    val auxRect = RectF(aux)
                    val auxArea = (auxRect.width() * auxRect.height()).coerceAtLeast(1f)
                    val textInter = RectF()
                    val textInterArea = if (textInter.setIntersect(auxRect, textReach)) {
                        textInter.width() * textInter.height()
                    } else 0f
                    val bubbleInter = RectF()
                    val bubbleInterArea = if (hasDistinctBubbleBounds && bubbleInter.setIntersect(auxRect, RectF(bubbleBox))) {
                        bubbleInter.width() * bubbleInter.height()
                    } else 0f
                    val meaningfulOverlap = if (hasDistinctBubbleBounds) {
                        bubbleInterArea >= auxArea * 0.50f || textInterArea >= auxArea * 0.25f
                    } else {
                        textInterArea >= auxArea * 0.25f
                    }
                    if (!meaningfulOverlap) continue
                    val growX = max(10f, auxRect.width() * 0.10f)
                    val growY = max(10f, auxRect.height() * 0.10f)
                    val grown = RectF(
                        (auxRect.left - growX).coerceAtLeast(0f),
                        (auxRect.top - growY).coerceAtLeast(0f),
                        (auxRect.right + growX).coerceAtMost(sourceBitmap.width.toFloat()),
                        (auxRect.bottom + growY).coerceAtMost(sourceBitmap.height.toFloat())
                    )
                    if (safeAuxBubbleClip != null) {
                        if (safeAuxBubbleClip.width() <= 0f || safeAuxBubbleClip.height() <= 0f ||
                            !grown.intersect(safeAuxBubbleClip)
                        ) {
                            continue
                        }
                    }
                    if (grown.width() <= 0f || grown.height() <= 0f) continue
                    val grownArea = (grown.width() * grown.height()).coerceAtLeast(1f)
                    var coversProtectedText = false
                    for (other in protectedReaches) {
                        val inter = RectF()
                        if (inter.setIntersect(grown, other) &&
                            inter.width() * inter.height() > grownArea * 0.25f
                        ) {
                            coversProtectedText = true
                            break
                        }
                    }
                    if (coversProtectedText) continue
                    var coversOtherText = false
                    for (other in otherTextReaches) {
                        val inter = RectF()
                        if (inter.setIntersect(grown, other) &&
                            inter.width() * inter.height() > grownArea * 0.25f
                        ) {
                            coversOtherText = true
                            break
                        }
                    }
                    if (coversOtherText) {
                        // Çevrilmiş komşunun üstü düz renkle kapatılmaz; bölge
                        // yapay zekâ arka plan onarımına bırakılır.
                        val skipped = Rect()
                        grown.round(skipped)
                        skippedAuxBoxes.add(skipped)
                        continue
                    }
                    if (auxUseGradient) {
                        paintGradientMatchedInterior(
                            canvas = canvas,
                            sourceBitmap = sourceBitmap,
                            maskRect = grown,
                            bubbleBox = if (hasDistinctBubbleBounds) bubbleBox else Rect(),
                            isDarkBubble = block.isDarkBubble,
                            fallbackColor = maskColor
                        )
                    } else {
                        val auxRadius = (min(grown.width(), grown.height()) * 0.35f).coerceIn(4f, 24f)
                        canvas.drawRoundRect(grown, auxRadius, auxRadius, paint)
                    }
                    val paintedAux = Rect()
                    grown.round(paintedAux)
                    paintedRects.add(paintedAux)
                }
            }
        }
        return MaskedTextResult(resultBitmap, paintedRects, skippedAuxBoxes)
    }

    internal fun isColoredOrGradientRegion(
        bitmap: Bitmap,
        maskRect: RectF,
        maskColor: Int,
        isDarkBubble: Boolean
    ): Boolean {
        if (bitmap.isRecycled || bitmap.width < 4 || bitmap.height < 4) return false
        val r = Color.red(maskColor)
        val g = Color.green(maskColor)
        val b = Color.blue(maskColor)
        val chroma = max(r, max(g, b)) - min(r, min(g, b))
        val lum = r * 0.299f + g * 0.587f + b * 0.114f
        // Tek renkli düz pastel/gri/koyu balonları gereksiz yere satır gradyanına (zebra banding)
        // sokma; yalnızca kenarlar arasında gerçek renk/parlaklık gradyanı varsa true döndür.

        val left = maskRect.left.roundToInt().coerceIn(0, bitmap.width - 1)
        val right = maskRect.right.roundToInt().coerceIn(left, bitmap.width - 1)
        val top = maskRect.top.roundToInt().coerceIn(0, bitmap.height - 1)
        val bottom = maskRect.bottom.roundToInt().coerceIn(top, bitmap.height - 1)

        fun edgeMedianLumaAndChroma(xs: IntProgression, ys: IntProgression): Pair<Float, Int> {
            val lums = ArrayList<Float>(16)
            val chromas = ArrayList<Int>(16)
            for (y in ys) {
                for (x in xs) {
                    val px = bitmap.getPixel(x, y)
                    val pr = Color.red(px)
                    val pg = Color.green(px)
                    val pb = Color.blue(px)
                    val pxLum = pr * 0.299f + pg * 0.587f + pb * 0.114f
                    val pxChroma = max(pr, max(pg, pb)) - min(pr, min(pg, pb))
                    val isColoredInkInWhiteBubble = !isDarkBubble && lum >= 210f && chroma <= 18 && pxChroma >= 45 && pxLum < 228f
                    val isInkOutlier = (!isDarkBubble && pxLum < 110f) || isColoredInkInWhiteBubble || (isDarkBubble && lum < 120f && pxLum > 150f)
                    // Reject exterior artwork/border pixels that differ sharply from bubble interior luminance
                    val isExteriorArtwork = abs(pxLum - lum) > 45f
                    if (!isInkOutlier && !isExteriorArtwork) {
                        lums.add(pxLum)
                        chromas.add(max(pr, max(pg, pb)) - min(pr, min(pg, pb)))
                    }
                }
            }
            if (lums.isEmpty()) return lum to 0
            lums.sort()
            chromas.sort()
            return lums[lums.size / 2] to chromas[chromas.size / 2]
        }

        // Inset 20% away from rectangle corners so oval speech-bubble exterior artwork
        // never fools a plain white/solid bubble into entering row-gradient mode.
        val insetX = ((right - left) * 0.20f).roundToInt()
        val insetY = ((bottom - top) * 0.20f).roundToInt()
        val innerL = (left + insetX).coerceAtMost(right)
        val innerR = (right - insetX).coerceAtLeast(innerL)
        val innerT = (top + insetY).coerceAtMost(bottom)
        val innerB = (bottom - insetY).coerceAtLeast(innerT)

        val stepX = max(1, (innerR - innerL) / 6)
        val stepY = max(1, (innerB - innerT) / 6)
        val (topLum, topChroma) = edgeMedianLumaAndChroma(innerL..innerR step stepX, top..top)
        val (botLum, botChroma) = edgeMedianLumaAndChroma(innerL..innerR step stepX, bottom..bottom)
        val (leftLum, leftChroma) = edgeMedianLumaAndChroma(left..left, innerT..innerB step stepY)
        val (rightLum, rightChroma) = edgeMedianLumaAndChroma(right..right, innerT..innerB step stepY)

        // Tek renkli düz pastel/lavanta/mavi balonlarda maxEdgeChroma yüksek olsa bile
        // kenarlar arası renk/parlaklık farkı (chromaDiff / lumaDiff) yoksa gradyan DEĞİLDİR;
        // düz dolgu ile sıfır zebra şeritlenme sağlanır.
        val chromaDiff = max(abs(topChroma - botChroma), abs(leftChroma - rightChroma))
        val lumaDiff = max(abs(topLum - botLum), abs(leftLum - rightLum))
        if (!isDarkBubble && lum >= 242f && chroma <= 10 && chromaDiff < 18 && lumaDiff < 40f) {
            return false
        }
        return chromaDiff >= 18 || lumaDiff >= 26f
    }

    /**
     * Paints a row-by-row horizontal gradient matched to the left and right outer edge
     * background colors inside [maskRect] (or [contourPath]) using a 5-row vertical
     * smoothing kernel `[1, 2, 4, 2, 1]` so colored or gradient webtoon bubbles erase
     * smoothly without horizontal zebra banding.
     */
    internal fun paintGradientMatchedInterior(
        canvas: Canvas,
        sourceBitmap: Bitmap,
        maskRect: RectF,
        bubbleBox: Rect,
        isDarkBubble: Boolean,
        fallbackColor: Int,
        contourPath: Path? = null,
        isRectBubble: Boolean = false
    ) {
        if (sourceBitmap.isRecycled || sourceBitmap.width <= 0 || sourceBitmap.height <= 0) return
        if (maskRect.width() <= 0f || maskRect.height() <= 0f) return

        val clipShape = contourPath ?: Path().apply {
            if (isRectBubble) {
                val radius = (min(maskRect.width(), maskRect.height()) * 0.18f).coerceIn(2f, 10f)
                addRoundRect(maskRect, radius, radius, Path.Direction.CW)
            } else {
                addOval(maskRect, Path.Direction.CW)
            }
        }

        val hasBubbleClamp = !bubbleBox.isEmpty
        val edgeInset = if (hasBubbleClamp) {
            min(8, max(5, bubbleBox.width() / 16))
        } else {
            0
        }
        val minSampleX = if (hasBubbleClamp) {
            (bubbleBox.left + edgeInset).coerceIn(0, sourceBitmap.width - 1)
        } else {
            0
        }
        val maxSampleX = if (hasBubbleClamp) {
            (bubbleBox.right - 1 - edgeInset).coerceIn(minSampleX, sourceBitmap.width - 1)
        } else {
            sourceBitmap.width - 1
        }
        val topY = maskRect.top.toInt().coerceIn(0, sourceBitmap.height - 1)
        val botY = ceil(maskRect.bottom.toDouble()).toInt().coerceIn(topY + 1, sourceBitmap.height)
        val stripH = ((botY - topY) / 40).coerceIn(2, 4)

        val fallbackR = Color.red(fallbackColor)
        val fallbackG = Color.green(fallbackColor)
        val fallbackB = Color.blue(fallbackColor)
        val fallbackLum = fallbackR * 0.299f + fallbackG * 0.587f + fallbackB * 0.114f

        fun sampleSideColor(anchorX: Int, y: Int): Int? {
            val candidates = ArrayList<Pair<Int, Float>>(9)
            for (dx in -4..4) {
                val sx = (anchorX + dx).coerceIn(minSampleX, maxSampleX)
                val px = sourceBitmap.getPixel(sx, y)
                val pr = Color.red(px)
                val pg = Color.green(px)
                val pb = Color.blue(px)
                val lum = pr * 0.299f + pg * 0.587f + pb * 0.114f
                val isInkOrHairOutlier = (!isDarkBubble && lum < 110f) ||
                    (isDarkBubble && fallbackLum < 120f && lum > 150f)
                // Guard against sampling exterior dark/colored artwork across curved oval walls,
                // which previously caused horizontal barcode/zebra striping inside speech bubbles.
                val maxChannelDiff = max(abs(pr - fallbackR), max(abs(pg - fallbackG), abs(pb - fallbackB)))
                val isExteriorArtwork = abs(lum - fallbackLum) > 40f || maxChannelDiff > 55
                if (!isInkOrHairOutlier && !isExteriorArtwork) {
                    candidates.add(px to lum)
                }
            }
            if (candidates.isEmpty()) return null
            candidates.sortBy { it.second }
            return candidates[candidates.size / 2].first
        }

        val rowBounds = ArrayList<Pair<Int, Int>>()
        val rawLeftColors = ArrayList<Int>()
        val rawRightColors = ArrayList<Int>()
        var prevLeft = fallbackColor
        var prevRight = fallbackColor

        val ovalCenterX = if (hasBubbleClamp) bubbleBox.exactCenterX() else maskRect.centerX()
        val ovalCenterY = if (hasBubbleClamp) bubbleBox.exactCenterY() else maskRect.centerY()
        val ovalRx = (if (hasBubbleClamp) bubbleBox.width() * 0.44f else maskRect.width() * 0.46f).coerceAtLeast(4f)
        val ovalRy = (if (hasBubbleClamp) bubbleBox.height() * 0.46f else maskRect.height() * 0.48f).coerceAtLeast(4f)

        var y0 = topY
        while (y0 < botY) {
            val y1 = min(botY, y0 + stripH)
            val sampleY = ((y0 + y1) / 2).coerceIn(0, sourceBitmap.height - 1)
            val normY = ((sampleY - ovalCenterY) / ovalRy).coerceIn(-0.98f, 0.98f)
            val rowHalfW = ovalRx * kotlin.math.sqrt((1f - normY * normY).coerceAtLeast(0.04f))
            val ovalSafeL = (ovalCenterX - rowHalfW).roundToInt()
            val ovalSafeR = (ovalCenterX + rowHalfW).roundToInt()
            val leftAnchorX = max((maskRect.left - 2f).roundToInt(), ovalSafeL).coerceIn(minSampleX, maxSampleX)
            val rightAnchorX = min((maskRect.right + 2f).roundToInt(), ovalSafeR).coerceIn(leftAnchorX, maxSampleX)

            val sampledL = sampleSideColor(leftAnchorX, sampleY)
            val sampledR = sampleSideColor(rightAnchorX, sampleY)
            val cL = sampledL ?: sampledR ?: prevLeft
            val cR = sampledR ?: sampledL ?: prevRight
            prevLeft = cL
            prevRight = cR

            rowBounds.add(y0 to y1)
            rawLeftColors.add(cL)
            rawRightColors.add(cR)
            y0 = y1
        }
        if (rowBounds.isEmpty()) return

        fun smoothChannelRows(colors: List<Int>): IntArray {
            val weights = intArrayOf(1, 2, 3, 4, 3, 2, 1)
            val count = colors.size
            val smoothed = IntArray(count)
            for (i in 0 until count) {
                var sumR = 0
                var sumG = 0
                var sumB = 0
                var weightSum = 0
                for (k in -3..3) {
                    val idx = (i + k).coerceIn(0, count - 1)
                    val w = weights[k + 3]
                    val c = colors[idx]
                    sumR += Color.red(c) * w
                    sumG += Color.green(c) * w
                    sumB += Color.blue(c) * w
                    weightSum += w
                }
                smoothed[i] = Color.rgb(
                    (sumR / weightSum).coerceIn(0, 255),
                    (sumG / weightSum).coerceIn(0, 255),
                    (sumB / weightSum).coerceIn(0, 255)
                )
            }
            return smoothed
        }

        val smoothedLeft = smoothChannelRows(rawLeftColors)
        val smoothedRight = smoothChannelRows(rawRightColors)
        val stripPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        canvas.save()
        canvas.clipPath(clipShape)
        try {
            for (i in rowBounds.indices) {
                val (rowTop, rowBot) = rowBounds[i]
                val midY = ((rowTop + rowBot) * 0.5f)
                val cL = smoothedLeft[i]
                val cR = smoothedRight[i]
                if (cL == cR) {
                    stripPaint.shader = null
                    stripPaint.color = cL
                } else {
                    stripPaint.shader = LinearGradient(
                        maskRect.left,
                        midY,
                        maskRect.right,
                        midY,
                        cL,
                        cR,
                        Shader.TileMode.CLAMP
                    )
                }
                canvas.drawRect(maskRect.left - 1f, rowTop.toFloat(), maskRect.right + 1f, rowBot.toFloat(), stripPaint)
            }
        } finally {
            canvas.restore()
        }
    }

    fun sampleSpeechBubbleColor(bitmap: Bitmap, rect: Rect, isDarkBubble: Boolean): Int {
        val width = bitmap.width
        val height = bitmap.height
        if (width <= 0 || height <= 0 || rect.isEmpty) {
            return if (isDarkBubble) Color.rgb(18, 18, 18) else Color.WHITE
        }
        val sampledColors = mutableListOf<Int>()
        // Sample inside the text region (spaces between glyphs are guaranteed bubble interior)
        // plus a tight 2..4px rim, avoiding 6..9px exterior panel artwork contamination.
        val inL = rect.left.coerceIn(0, width - 1)
        val inT = rect.top.coerceIn(0, height - 1)
        val inR = (rect.right - 1).coerceIn(inL, width - 1)
        val inB = (rect.bottom - 1).coerceIn(inT, height - 1)
        val gridStepX = max(2, (inR - inL) / 8)
        val gridStepY = max(2, (inB - inT) / 8)
        for (y in inT..inB step gridStepY) {
            for (x in inL..inR step gridStepX) {
                sampledColors.add(bitmap.getPixel(x, y))
            }
        }
        // Dış halkayı yalnızca iç örnekleme yetersizse (<16 piksel) yedek olarak ekle;
        // böylece beyaz sayfa zemini üzerindeki renkli balonlar dış kenar yüzünden beyaza dönmez.
        if (sampledColors.size < 16) {
            for (dist in listOf(2, 4)) {
                val left = (rect.left - dist).coerceIn(0, width - 1)
                val top = (rect.top - dist).coerceIn(0, height - 1)
                val right = (rect.right + dist).coerceIn(0, width - 1)
                val bottom = (rect.bottom + dist).coerceIn(0, height - 1)

                val stepX = max(2, (right - left) / 8)
                for (x in left..right step stepX) {
                    sampledColors.add(bitmap.getPixel(x, top))
                    sampledColors.add(bitmap.getPixel(x, bottom))
                }
                val stepY = max(2, (bottom - top) / 8)
                for (y in top..bottom step stepY) {
                    sampledColors.add(bitmap.getPixel(left, y))
                    sampledColors.add(bitmap.getPixel(right, y))
                }
            }
        }

        if (sampledColors.isEmpty()) {
            return if (isDarkBubble) Color.rgb(18, 18, 18) else Color.WHITE
        }

        val withLuma = sampledColors.map { c ->
            c to (Color.red(c) * 0.299 + Color.green(c) * 0.587 + Color.blue(c) * 0.114)
        }
        val pool: List<Int> = if (isDarkBubble) {
            val nonWhite = withLuma.filter { it.second < 198.0 }.sortedBy { it.second }
            if (nonWhite.isEmpty()) {
                return Color.rgb(18, 18, 18)
            }
            val nonWhiteMedianLum = nonWhite[nonWhite.size / 2].second
            if (nonWhiteMedianLum < 55.0) {
                val darkPool = nonWhite.filter { it.second < 80.0 }.map { it.first }
                if (darkPool.isNotEmpty()) darkPool else nonWhite.map { it.first }
            } else {
                val coloredPool = nonWhite.filter {
                    it.second >= 40.0 && abs(it.second - nonWhiteMedianLum) <= 35.0
                }.map { it.first }
                if (coloredPool.isNotEmpty()) coloredPool else nonWhite.map { it.first }
            }
        } else {
            // If a strong share of interior/rim pixels are crisp neutral white, snap directly to WHITE
            // so exterior grey/blue artwork near tight bubble edges never tints a white bubble muddy grey.
            val pureWhiteCount = withLuma.count { (c, lum) ->
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)
                val chroma = max(r, max(g, b)) - min(r, min(g, b))
                lum > 236.0 && chroma <= 10
            }
            if (pureWhiteCount * 100 >= withLuma.size * 40) {
                return Color.WHITE
            }
            val brightCount = withLuma.count { it.second > 185.0 }
            if (brightCount * 100 >= withLuma.size * 35) {
                val lightPool = withLuma.filter { it.second > 180.0 }.map { it.first }
                if (lightPool.isNotEmpty()) lightPool else sampledColors
            } else {
                val nonInk = withLuma.filter { it.second >= 45.0 }.sortedBy { it.second }
                if (nonInk.isNotEmpty()) {
                    val medianLum = nonInk[nonInk.size / 2].second
                    val coloredPool = nonInk.filter { abs(it.second - medianLum) <= 35.0 }.map { it.first }
                    if (coloredPool.isNotEmpty()) coloredPool else nonInk.map { it.first }
                } else {
                    sampledColors
                }
            }
        }
        // Bağımsız kanal medyanı yerine medyan RGB'ye en yakın gerçek pikseli (medoid) seçerek
        // iki tonlu/renkli balonlarda çamurlu ara renk oluşumunu engelle.
        val rs = IntArray(pool.size) { Color.red(pool[it]) }.apply { sort() }
        val gs = IntArray(pool.size) { Color.green(pool[it]) }.apply { sort() }
        val bs = IntArray(pool.size) { Color.blue(pool[it]) }.apply { sort() }
        val medR = rs[rs.size / 2]
        val medG = gs[gs.size / 2]
        val medB = bs[bs.size / 2]
        val representative = pool.minByOrNull { c ->
            val dr = Color.red(c) - medR
            val dg = Color.green(c) - medG
            val db = Color.blue(c) - medB
            dr * dr + dg * dg + db * db
        } ?: Color.rgb(medR, medG, medB)
        val repR = Color.red(representative)
        val repG = Color.green(representative)
        val repB = Color.blue(representative)
        val repLum = repR * 0.299 + repG * 0.587 + repB * 0.114
        val repChroma = max(repR, max(repG, repB)) - min(repR, min(repG, repB))

        return if (!isDarkBubble) {
            if (repLum > 236.0 && repChroma <= 10) Color.WHITE else representative
        } else {
            // Saf siyah (#000000) veya koyu lacivert balonları zorla gri (18,18,18) yapma.
            representative
        }
    }

    suspend fun translateWithMlKit(text: String, originLanguage: String, targetLangCode: String): String =
        withContext(Dispatchers.IO) {
            translateOffline(text, originLanguage, targetLangCode)
        }

    suspend fun translateWithDeepL(
        text: String,
        apiKey: String,
        originLang: String,
        targetLangCode: String
    ): String = withContext(Dispatchers.IO) {
        val cleanKey = apiKey.trim()
        if (cleanKey.isBlank()) {
            return@withContext ""
        }
        val targetLang = TranslationLanguages.deeplTarget(targetLangCode) ?: return@withContext ""
        deepLSemaphore.withPermit {
            val isFreeTier = cleanKey.endsWith(":fx", ignoreCase = true)
            val endpoint = if (isFreeTier) "https://api-free.deepl.com/v2/translate" else "https://api.deepl.com/v2/translate"
            val sourceLangCode = TranslationLanguages.deeplTarget(
                TranslationLanguages.codeForDisplayName(originLang) ?: ""
            )?.substringBefore('-')
            try {
                val formBuilder = okhttp3.FormBody.Builder()
                    .add("text", text)
                    .add("target_lang", targetLang)
                if (sourceLangCode != null) {
                    formBuilder.add("source_lang", sourceLangCode)
                }
                val request = Request.Builder()
                    .url(endpoint)
                    .header("Authorization", "DeepL-Auth-Key $cleanKey")
                    .post(formBuilder.build())
                    .build()
                executeCancellable(request).use { response ->
                    if (!response.isSuccessful) return@use ""
                    val body = response.body?.string() ?: return@use ""
                    val json = JSONObject(body)
                    val translations = json.getJSONArray("translations")
                    if (translations.length() > 0) {
                        translations.getJSONObject(0).getString("text")
                    } else {
                        ""
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ""
            }
        }
    }

    suspend fun translateBlocks(
        requests: List<TranslationRequest>,
        engine: String,
        userGeminiApiKey: String,
        userDeepLApiKey: String = "",
        originLang: String,
        targetLangCode: String,
        turkishConvertEnabled: Boolean,
        geminiModel: String = "gemini-flash-latest"
    ): TranslationOutcome = withContext(Dispatchers.IO) {
        if (requests.isEmpty()) return@withContext TranslationOutcome(emptyList())
        val results = arrayOfNulls<TranslationResult>(requests.size)
        val indicesToTranslate = mutableListOf<Int>()
        val convertTurkishChars = turkishConvertEnabled && targetLangCode == "tr"
        val targetEnglishName = TranslationLanguages.englishName(targetLangCode) ?: "English"
        for (i in requests.indices) {
            val clean = requests[i].text.trim()
            if (clean.isBlank()) {
                results[i] = TranslationResult(requests[i].id, null, "Kaynak metin boş")
                continue
            }
            val cached = correctionDao.getCorrectionForText(clean, targetLangCode)
                ?: correctionDao.getCorrectionForText(normalizeForCache(clean), targetLangCode)
            if (cached != null) {
                results[i] = TranslationResult(
                    requests[i].id,
                    postProcessTranslatedOutput(
                        cached.turkishText,
                        convertTurkishChars,
                        targetLangCode,
                        normalizeCasing = false,
                        sourceText = clean
                    )
                )
            } else {
                indicesToTranslate.add(i)
            }
        }
        if (indicesToTranslate.isEmpty()) {
            return@withContext TranslationOutcome(
                results.mapIndexed { index, result ->
                    result ?: TranslationResult(requests[index].id, null, "Çeviri sonucu üretilmedi")
                }
            )
        }

        // Never fall back to a developer key compiled into the APK. Each user
        // must provide their own key in settings for Gemini requests.
        val effectiveGeminiKey = userGeminiApiKey.trim()
        val normalizedEngine = engine.trim()
        val isGeminiSelected = normalizedEngine.equals("Gemini", ignoreCase = true)
        val isDeepLSelected = normalizedEngine.equals("DeepL", ignoreCase = true)
        val warnings = mutableListOf<String>()
        if (isGeminiSelected && effectiveGeminiKey.isBlank()) {
            warnings += "Gemini API anahtarı girilmemiş; yedek çeviri motorları kullanılıyor. Ayarlar bölümünden anahtar ekleyin."
        }
        if (isDeepLSelected && userDeepLApiKey.isBlank()) {
            warnings += "DeepL API anahtarı girilmemiş; yedek çeviri motorları kullanılıyor. Ayarlar bölümünden anahtar ekleyin."
        }
        val pendingRequests = indicesToTranslate.map { requests[it] }
        val pendingTexts = pendingRequests.map { it.text }
        var batchTranslated: List<String?>? = null
        val batchAttemptedEngines = mutableSetOf<String>()
        var geminiFailure: String? = null

        if (isDeepLSelected && userDeepLApiKey.isNotBlank()) {
            batchAttemptedEngines.add("DeepL")
            batchTranslated = coroutineScope {
                pendingTexts.map { text ->
                    async { translateWithDeepL(text, userDeepLApiKey, originLang, targetLangCode) }
                }.awaitAll()
            }
        }

        val useGeminiFirst = batchTranslated == null &&
            (isGeminiSelected || normalizedEngine.equals("Otomatik", ignoreCase = true)) &&
            effectiveGeminiKey.isNotBlank()
        if (useGeminiFirst) {
            batchAttemptedEngines.add("Gemini")
            batchTranslated = try {
                // Birden çok model/deneme üst üste binerse sayfa dakikalarca
                // "çeviriliyor" ekranında kalabiliyordu.
                withTimeoutOrNull(GEMINI_TOTAL_TIMEOUT_MS) {
                    translateBatchViaGemini(
                        texts = pendingTexts,
                        apiKey = effectiveGeminiKey,
                        preferredModel = geminiModel,
                        targetEnglishName = targetEnglishName,
                        requests = pendingRequests
                    )
                } ?: run {
                    geminiFailure = "zaman aşımı"
                    null
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                geminiFailure = e.message?.take(140) ?: e.javaClass.simpleName
                null
            }
            if (geminiFailure != null && isGeminiSelected) {
                warnings += "Gemini çevirisi başarısız ($geminiFailure); yedek motorlar denendi."
            }
        }

        var batchUsedCascade = false
        if (batchTranslated == null || batchTranslated.size != pendingTexts.size) {
            val fallbackEngine = if (engine.equals("Gemini", ignoreCase = true) || engine.equals("Otomatik", ignoreCase = true)) "Google" else engine
            batchUsedCascade = true
            batchTranslated = coroutineScope {
                pendingTexts.map { text ->
                    async {
                        cascadeSemaphore.withPermit {
                            translateSingleCascade(
                                text,
                                fallbackEngine,
                                effectiveGeminiKey,
                                userDeepLApiKey,
                                originLang,
                                targetLangCode,
                                geminiModel,
                                batchAttemptedEngines
                            )
                        }
                    }
                }.awaitAll()
            }
        }

        val finalizedBatchTranslations = batchTranslated.orEmpty()
        val fallbackResults = coroutineScope {
            val fallbackJobs = indicesToTranslate.indices.mapNotNull { idx ->
                val translated = finalizedBatchTranslations.getOrNull(idx)?.takeIf { it.isNotBlank() }.orEmpty()
                // Kaynak metinle aynı gelen sonuç (isim, kısaltma, zaten hedef
                // dilde olan söz) başarısızlık sayılmaz; aksi halde her isim
                // için tüm motorlar + ML Kit model indirmesi tetikleniyordu.
                val needsFallback = !batchUsedCascade && translated.isBlank()
                if (!needsFallback) {
                    null
                } else {
                    idx to async {
                        cascadeSemaphore.withPermit {
                            translateSingleCascade(
                                requests[indicesToTranslate[idx]].text,
                                "Google",
                                effectiveGeminiKey,
                                userDeepLApiKey,
                                originLang,
                                targetLangCode,
                                geminiModel,
                                batchAttemptedEngines
                            )
                        }
                    }
                }
            }
            fallbackJobs.map { (idx, deferred) -> idx to deferred.await() }.toMap()
        }

        for (idx in indicesToTranslate.indices) {
            val originalIndex = indicesToTranslate[idx]
            val request = requests[originalIndex]
            var translated = finalizedBatchTranslations.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: ""
            if (fallbackResults.containsKey(idx)) {
                translated = fallbackResults[idx].orEmpty()
            }
            if (translated.isBlank()) {
                val error = "Tüm çeviri sağlayıcıları boş veya başarısız sonuç döndürdü"
                Log.e("TranslationService", "Çeviri başarısız: id=${request.id}, error=$error")
                results[originalIndex] = TranslationResult(request.id, null, error)
                continue
            }
            translated = postProcessTranslatedOutput(
                translated,
                convertTurkishChars,
                targetLangCode,
                sourceText = request.text
            )
            results[originalIndex] = TranslationResult(request.id, translated)
        }
        TranslationOutcome(
            results = results.mapIndexed { index, result ->
                result ?: TranslationResult(requests[index].id, null, "Çeviri sonucu üretilmedi")
            },
            warning = warnings.takeIf { it.isNotEmpty() }?.joinToString(" "),
        )
    }

    private suspend fun translateSingleCascade(
        text: String,
        primaryEngine: String,
        geminiKey: String,
        deepLKey: String,
        originLang: String,
        targetLangCode: String,
        geminiModel: String,
        skipEngines: Set<String> = emptySet()
    ): String? {
        if (isLikelyUntranslatableToken(text)) return text
        val targetEnglishName = TranslationLanguages.englishName(targetLangCode) ?: "English"

        // Engine names can come from persisted/user settings with arbitrary
        // casing (for example "deepl" or "google"). Normalize the known
        // names once so skipEngines and the dispatch below use the same keys.
        fun canonicalEngineName(name: String): String = when (name.trim().lowercase(Locale.ROOT)) {
            "deepl" -> "DeepL"
            "gemini" -> "Gemini"
            "google" -> "Google"
            "mymemory" -> "MyMemory"
            "ml kit", "mlkit", "offline" -> "ML Kit"
            else -> name.trim()
        }

        val normalizedPrimaryEngine = canonicalEngineName(primaryEngine)
        val normalizedSkipEngines = skipEngines
            .mapTo(mutableSetOf()) { canonicalEngineName(it).lowercase(Locale.ROOT) }
        val engines = mutableListOf<String>()
        if (normalizedPrimaryEngine.isNotBlank() &&
            normalizedPrimaryEngine.lowercase(Locale.ROOT) !in normalizedSkipEngines
        ) {
            engines.add(normalizedPrimaryEngine)
        }
        // Kullanıcı açıkça çevrimdışı (ML Kit) motoru seçtiyse metni gizlice buluta gönderme.
        if (normalizedPrimaryEngine != "ML Kit") {
            listOf("Google", "MyMemory", "DeepL", "Gemini").forEach {
                if (it.lowercase(Locale.ROOT) !in normalizedSkipEngines && !engines.contains(it)) {
                    engines.add(it)
                }
            }
        }

        for (curEngine in engines) {
            try {
                val res = when (curEngine) {
                    "DeepL" -> if (deepLKey.isNotBlank()) translateWithDeepL(text, deepLKey, originLang, targetLangCode) else ""
                    "Gemini" -> if (geminiKey.isNotBlank()) translateSingleViaGemini(text, geminiKey, geminiModel, targetEnglishName) else ""
                    "ML Kit", "Offline" -> translateOffline(text, originLang, targetLangCode)
                    "Google" -> translateViaGoogle(text, targetLangCode)
                    "MyMemory" -> translateViaMyMemory(text, targetLangCode)
                    else -> ""
                }
                if (res.isNotBlank() && !res.contains("Translation Error", ignoreCase = true)) {
                    return res
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
            }
        }
        return null
    }

    private suspend fun translateBatchViaGemini(
        texts: List<String>,
        apiKey: String,
        preferredModel: String = "gemini-flash-latest",
        targetEnglishName: String = "Turkish",
        requests: List<TranslationRequest>? = null
    ): List<String?> = withContext(Dispatchers.IO) {
        translateBatchViaGeminiInternal(texts, apiKey, preferredModel, targetEnglishName, depth = 0, requests = requests)
    }

    private suspend fun translateBatchViaGeminiInternal(
        texts: List<String>,
        apiKey: String,
        preferredModel: String,
        targetEnglishName: String,
        depth: Int,
        requests: List<TranslationRequest>? = null
    ): List<String?> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val models = mutableListOf<String>()
        if (preferredModel.isNotBlank() && !preferredModel.startsWith("gemini-1.5-")) {
            models.add(preferredModel)
        }
        listOf("gemini-flash-latest", "gemini-3.8-flash", "gemini-3.5-flash-lite").forEach {
            if (!models.contains(it)) models.add(it)
        }

        val alignedRequests = requests?.takeIf { it.size == texts.size }
        val jsonArrayInput = JSONArray()
        texts.forEachIndexed { idx, t ->
            val obj = JSONObject().put("i", idx).put("t", t)
            val hint = alignedRequests?.getOrNull(idx)
            hint?.maxCharsHint?.let { maxC ->
                obj.put("max", maxC)
                if (maxC <= 32) obj.put("tight", true)
            }
            hint?.shapeHint?.let { obj.put("shape", it) }
            jsonArrayInput.put(obj)
        }

        val prompt = buildString {
            appendLine("You are an expert manga and webtoon dialogue translator into natural, expressive $targetEnglishName.")
            appendLine("CRITICAL RULES:")
            appendLine("1. Contextual Scene Flow: Read these dialogue entries as speech from a single continuous manga page/scene. Understand characters, context, and emotion.")
            appendLine("2. Punchy Comic Phrasing & Bubble Budget: Keep dialogue punchy, lively, and concise so it fits comfortably inside manga speech bubbles. When an entry includes \"max\" (target character budget) or \"shape\" (\"narrow\"/\"wide\"), stay close to or under \"max\" characters using natural, tight comic dialogue without losing meaning—especially for \"narrow\" vertical bubbles.")
            appendLine("3. Return ONLY a valid JSON array where each element is an object {\"i\": <original index>, \"t\": \"<$targetEnglishName translation>\"}. Cover every input index exactly once, in any order. Do not wrap in markdown or backticks.")
            appendLine("Input JSON:")
            append(jsonArrayInput.toString())
        }

        var lastError: Exception? = null
        var onlyParseFailures = true
        for (model in models) {
            try {
                val requestBody = JSONObject().apply {
                    val contentArr = JSONArray()
                    val contentObj = JSONObject()
                    val partsArr = JSONArray()
                    partsArr.put(JSONObject().put("text", prompt))
                    contentObj.put("parts", partsArr)
                    contentArr.put(contentObj)
                    put("contents", contentArr)
                    geminiGenerationConfig(model)?.let { put("generationConfig", it) }
                }
                val requestBodyData = requestBody.toString()
                    .toRequestBody("application/json".toMediaTypeOrNull())
                val safeModel = model.takeIf { Regex("^[a-zA-Z0-9._-]+$").matches(it) } ?: "gemini-flash-latest"
                val url = "https://generativelanguage.googleapis.com/v1beta/models/$safeModel:generateContent"
                val request = Request.Builder()
                    .url(url)
                    .header("x-goog-api-key", apiKey)
                    .post(requestBodyData)
                    .build()

                // Her model için ayrı süre tanı; düşünme modu uzun süren model
                // tüm bütçeyi tüketip diğer modelleri denemeden çeviriyi
                // Google'a düşürmesin.
                val parsed = withTimeoutOrNull(GEMINI_MODEL_TIMEOUT_MS) {
                    executeCancellable(request, geminiClient).use { response ->
                        if (!response.isSuccessful) {
                            val err = response.body?.string() ?: ""
                            throw GeminiHttpException(response.code, "Gemini API Error ($model - HTTP ${response.code}): $err")
                        }
                        val body = response.body?.string()
                            ?: throw GeminiBatchParseException("Gemini API boş yanıt döndürdü ($model)")
                        parseGeminiBatchResponse(body, texts.size, model)
                    }
                } ?: throw IOException("$model zaman aşımı")
                return@withContext parsed
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is GeminiHttpException && e.statusCode in setOf(401, 403)) {
                    throw e
                }
                if (e !is GeminiBatchParseException) onlyParseFailures = false
                lastError = e
                Log.w(TAG, "Model $model failed: ${e.message}")
            }
        }

        if (onlyParseFailures && lastError is GeminiBatchParseException && texts.size > 1 && depth < 2) {
            Log.w(TAG, "Batch bölünüyor (depth=$depth, size=${texts.size})")
            val mid = texts.size / 2
            val left = try {
                translateBatchViaGeminiInternal(texts.subList(0, mid), apiKey, preferredModel, targetEnglishName, depth + 1, alignedRequests?.subList(0, mid))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sol Gemini alt grubu başarısız; diğer sonuçlar korunuyor: ${e.message}")
                List<String?>(mid) { null }
            }
            val rightSize = texts.size - mid
            val right = try {
                translateBatchViaGeminiInternal(texts.subList(mid, texts.size), apiKey, preferredModel, targetEnglishName, depth + 1, alignedRequests?.subList(mid, alignedRequests.size))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Sağ Gemini alt grubu başarısız; diğer sonuçlar korunuyor: ${e.message}")
                List<String?>(rightSize) { null }
            }
            return@withContext left + right
        }
        throw (lastError ?: IOException("All Gemini model attempts failed"))
    }

    private fun geminiGenerationConfig(model: String): JSONObject? {
        // Gemini 3.8/flash-latest varsayılan olarak "medium" düşünme seviyesiyle
        // çalışıyor; kısa manga diyaloglarında bu gecikme zaman aşımına yol
        // açıyordu. 3.x için en düşük desteklenen seviyeyi, 2.5 için sıfır
        // düşünme bütçesini kullan.
        val thinking = when {
            model.startsWith("gemini-2.5-flash", ignoreCase = true) ->
                JSONObject().put("thinkingBudget", 0)
            model.startsWith("gemini-3", ignoreCase = true) ->
                JSONObject().put(
                    "thinkingLevel",
                    if (model.contains("flash-lite", ignoreCase = true)) "minimal" else "low",
                )
            model.equals("gemini-flash-latest", ignoreCase = true) ->
                JSONObject().put("thinkingLevel", "low")
            else -> null
        } ?: return null
        return JSONObject().put("thinkingConfig", thinking)
    }

    private fun parseGeminiBatchResponse(body: String, expected: Int, model: String): List<String> {
        try {
            val json = JSONObject(body)
            val candidates = json.optJSONArray("candidates")
                ?: throw GeminiBatchParseException("Gemini yanıtında aday bulunamadı ($model)")
            if (candidates.length() == 0) throw GeminiBatchParseException("Gemini boş aday listesi döndürdü ($model)")
            val candidate = candidates.getJSONObject(0)
            val content = candidate.optJSONObject("content")
                ?: throw GeminiBatchParseException("Gemini yanıtında içerik yok ($model)")
            val parts = content.optJSONArray("parts")
                ?: throw GeminiBatchParseException("Gemini yanıtında parts yok ($model)")
            if (parts.length() == 0) throw GeminiBatchParseException("Gemini boş parts döndürdü ($model)")
            // Gemini 3 modelleri düşünme parçaları döndürebilir; yanıtı
            // yalnızca ilk parçadan okumak JSON'un kaybolmasına yol açıyordu.
            val text = buildString {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    if (part.optBoolean("thought", false)) continue
                    append(part.optString("text", ""))
                }
            }.trim()
            if (text.isBlank()) throw GeminiBatchParseException("Gemini boş metin döndürdü ($model)")

            val startIdx = text.indexOf('[')
            val endIdx = text.lastIndexOf(']')
            val cleanJson = if (startIdx != -1 && endIdx != -1 && endIdx > startIdx) {
                text.substring(startIdx, endIdx + 1)
            } else {
                text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim()
            }
            return parseNumberedBatch(cleanJson, expected)
                ?: throw GeminiBatchParseException("Batch doğrulama başarısız ($model): eksik/hatalı indeks")
        } catch (e: GeminiBatchParseException) {
            throw e
        } catch (e: Exception) {
            throw GeminiBatchParseException("Gemini yanıtı ayrıştırılamadı ($model)", e)
        }
    }

    private fun parseNumberedBatch(cleanJson: String, expected: Int): List<String>? {
        return try {
            val arr = JSONArray(cleanJson)
            if (arr.length() == 0 || expected <= 0) return null
            val first = arr.opt(0)
            if (first is JSONObject && (first.has("i") || first.has("t"))) {
                val out = MutableList(expected) { "" }
                val seen = BooleanArray(expected)
                for (k in 0 until arr.length()) {
                    val o = arr.optJSONObject(k) ?: continue
                    val idx = o.optInt("i", -1)
                    if (idx in 0 until expected) {
                        val translation = o.optString("t", "").trim()
                        if (translation.isNotEmpty()) {
                            out[idx] = translation
                            seen[idx] = true
                        }
                    }
                }
                if (seen.all { it }) out else null
            } else {
                if (arr.length() != expected) return null
                val translations = MutableList(expected) { i -> arr.optString(i, "").trim() }
                if (translations.all { it.isNotEmpty() }) translations else null
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun translateSingleViaGemini(
        text: String,
        apiKey: String,
        model: String = "gemini-flash-latest",
        targetEnglishName: String = "Turkish"
    ): String = withContext(Dispatchers.IO) {
        val list = translateBatchViaGemini(listOf(text), apiKey, model, targetEnglishName)
        list.firstOrNull()?.takeIf { it.isNotBlank() } ?: ""
    }

    fun closeAllTranslators() {
        translatorCleanupScope.launch {
            translatorCloseMutex.withLock {
                val waitForUsers = translatorLifecycleMutex.withLock {
                    translatorCleanupInProgress = true
                    translatorsAvailable = CompletableDeferred()
                    if (activeTranslatorLeases == 0) null else noActiveTranslatorLeases
                }
                try {
                    waitForUsers?.await()
                    translatorLifecycleMutex.withLock {
                        translatorCache.values.forEach { translator ->
                            runCatching { translator.close() }
                        }
                        translatorCache.clear()
                        translatorMutexes.clear()
                    }
                    if (ppOcrV5EngineLazy.isInitialized()) {
                        runCatching { ppOcrV5Engine.close() }
                    }
                    if (ppOcrV5EnglishEngineLazy.isInitialized()) {
                        runCatching { ppOcrV5EnglishEngine.close() }
                    }
                    if (aotInpainterEngineLazy.isInitialized()) {
                        runCatching { aotInpainterEngine.releaseSession() }
                    }
                } finally {
                    translatorLifecycleMutex.withLock {
                        translatorCleanupInProgress = false
                        translatorsAvailable.complete(Unit)
                    }
                }
            }
        }
    }

    private suspend fun acquireTranslatorLease(
        cacheKey: String,
        sourceLangTag: String,
        targetLangTag: String
    ): TranslatorLease {
        while (true) {
            val lease = translatorLifecycleMutex.withLock {
                if (translatorCleanupInProgress) {
                    null
                } else {
                    val translator = translatorCache.computeIfAbsent(cacheKey) {
                        val options = TranslatorOptions.Builder()
                            .setSourceLanguage(sourceLangTag)
                            .setTargetLanguage(targetLangTag)
                            .build()
                        Translation.getClient(options)
                    }
                    val mutex = translatorMutexes.computeIfAbsent(cacheKey) { Mutex() }
                    activeTranslatorLeases++
                    if (activeTranslatorLeases == 1) {
                        noActiveTranslatorLeases = CompletableDeferred()
                    }
                    TranslatorLease(translator, mutex)
                }
            }
            if (lease != null) return lease

            val available = translatorLifecycleMutex.withLock { translatorsAvailable }
            available.await()
        }
    }

    private suspend fun releaseTranslatorLease() {
        translatorLifecycleMutex.withLock {
            activeTranslatorLeases--
            if (activeTranslatorLeases == 0) noActiveTranslatorLeases.complete(Unit)
        }
    }

    fun normalizeForCache(s: String): String {
        return s.trim().lowercase(Locale.ROOT).replace("\\s+".toRegex(), " ")
    }

    // Önbellekten yüklenen bloklara kullanıcı düzeltmelerini uygulamak için.
    suspend fun lookupCorrection(originalText: String, targetLangCode: String): String? {
        val clean = originalText.trim()
        if (clean.isBlank()) return null
        return (correctionDao.getCorrectionForText(clean, targetLangCode)
            ?: correctionDao.getCorrectionForText(normalizeForCache(clean), targetLangCode))?.turkishText
    }

    private suspend fun translateOffline(
        text: String,
        originLang: String,
        targetLangCode: String
    ): String = withContext(Dispatchers.IO) {
        val targetLangTag = TranslationLanguages.mlKitTag(targetLangCode) ?: return@withContext ""
        val hasCjk = text.any { it.code in 0x3040..0x9FAF }
        val hasHangul = text.any { it.code in 0xAC00..0xD7AF }
        val sourceLangTag = TranslationLanguages.mlKitTag(
            TranslationLanguages.codeForDisplayName(originLang) ?: ""
        ) ?: when {
            hasHangul -> "ko"
            hasCjk -> "ja"
            else -> "en"
        }
        if (sourceLangTag == targetLangTag) return@withContext text

        val cacheKey = "$sourceLangTag->$targetLangTag"
        val lease = acquireTranslatorLease(cacheKey, sourceLangTag, targetLangTag)
        try {
            lease.mutex.withLock {
                val translator = lease.translator
                val conditions = DownloadConditions.Builder().build()
                try {
                    val downloadOk = withTimeoutOrNull(60_000L) {
                        suspendCancellableCoroutine<Boolean> { continuation ->
                            translator.downloadModelIfNeeded(conditions)
                                .addOnSuccessListener {
                                    if (continuation.isActive) continuation.resume(true)
                                }
                                .addOnFailureListener {
                                    if (continuation.isActive) continuation.resume(false)
                                }
                        }
                    } ?: false
                    if (!downloadOk) return@withLock ""

                    val translatedText = withTimeoutOrNull(15_000L) {
                        suspendCancellableCoroutine<String> { continuation ->
                            translator.translate(text)
                                .addOnSuccessListener {
                                    if (continuation.isActive) continuation.resume(it)
                                }
                                .addOnFailureListener {
                                    if (continuation.isActive) continuation.resume("")
                                }
                        }
                    }
                    translatedText ?: ""
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    ""
                }
            }
        } finally {
            withContext(NonCancellable) {
                releaseTranslatorLease()
            }
        }
    }

    private suspend fun executeCancellable(
        request: Request,
        httpClient: OkHttpClient = client
    ): okhttp3.Response =
        suspendCancellableCoroutine { continuation ->
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : okhttp3.Callback {
                override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                    if (continuation.isActive) {
                        continuation.resume(response) { _, value, _ -> value.close() }
                    } else {
                        response.close()
                    }
                }
                override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                    if (continuation.isActive) {
                        continuation.resumeWithException(e)
                    }
                }
            })
        }

    private suspend fun translateViaGoogle(text: String, targetLangCode: String): String = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val targetCode = if (targetLangCode == "zh") "zh-CN" else targetLangCode
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=$targetCode&dt=t&q=$encoded"
            val request = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64)")
                .build()

            executeCancellable(request).use { response ->
                if (!response.isSuccessful) return@use ""
                val body = response.body?.string() ?: return@use ""
                val json = JSONArray(body)
                val sentences = json.optJSONArray(0) ?: return@use ""
                val sb = StringBuilder()
                for (i in 0 until sentences.length()) {
                    val sentence = sentences.optJSONArray(i)
                    if (sentence != null) {
                        val part = sentence.optString(0, "")
                        if (part.isNotEmpty() && part != "null") {
                            sb.append(part)
                        }
                    }
                }
                sb.toString()
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
    }

    private suspend fun translateViaMyMemory(text: String, targetLangCode: String): String = withContext(Dispatchers.IO) {
        try {
            val encoded = URLEncoder.encode(text, "UTF-8")
            val targetCode = if (targetLangCode == "zh") "zh-CN" else targetLangCode
            val url = "https://api.mymemory.translated.net/get?q=$encoded&langpair=autodetect|$targetCode"
            val request = Request.Builder().url(url).build()
            executeCancellable(request).use { response ->
                if (!response.isSuccessful) return@use ""
                val body = response.body?.string() ?: return@use ""
                val json = JSONObject(body)
                if (json.optInt("responseStatus", -1) != 200) return@use ""
                val resData = json.optJSONObject("responseData") ?: return@use ""
                val translated = resData.optString("translatedText", "").trim()
                if (translated.contains("MYMEMORY WARNING", ignoreCase = true)) "" else translated
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ""
        }
    }

    private fun cleanTranslatedOutput(text: String): String {
        var str = text.trim()
        // Remove hyphens only when they split a word across a line break ("e-\nposta").
        str = str.replace(
            Regex("([A-Za-zğüşıöçĞÜŞİÖÇ]+)-[ \\t]*\\r?\\n[ \\t]*([A-Za-zğüşıöçĞÜŞİÖÇ]+)"),
            "$1$2"
        )
        str = str.replace("\\s+".toRegex(), " ")
        return str.trim()
    }

    private fun postProcessTranslatedOutput(
        text: String,
        turkishConvertEnabled: Boolean,
        targetLangCode: String = "tr",
        normalizeCasing: Boolean = true,
        sourceText: String = ""
    ): String {
        val preCleaned = cleanTranslatedOutput(text)
        val cleaned = if (normalizeCasing) {
            normalizeTranslatedCasing(preCleaned, targetLangCode, sourceText)
        } else {
            preCleaned
        }
        return if (turkishConvertEnabled) convertTurkishChars(cleaned) else cleaned
    }

    private fun normalizeTranslatedCasing(
        text: String,
        targetLangCode: String,
        sourceText: String = ""
    ): String {
        if (text.isBlank()) return text
        val isTurkish = targetLangCode.equals("tr", ignoreCase = true)
        val locale = if (isTurkish) java.util.Locale("tr", "TR") else java.util.Locale.ROOT

        // Capture ASCII foreign proper names from the source text (e.g. RIKUTO, HIRONORI)
        // so Turkish Locale.lowercase() does not corrupt ASCII 'I' into dotless 'ı'.
        val sourceForeignNames: Set<String> = if (sourceText.isNotBlank()) {
            Regex("[A-Za-z]{3,}").findAll(sourceText)
                .map { it.value.lowercase(java.util.Locale.ROOT) }
                .toSet()
        } else {
            emptySet()
        }

        fun toAsciiKey(word: String): String = word
            .replace('İ', 'i').replace('I', 'i').replace('ı', 'i')
            .lowercase(java.util.Locale.ROOT)

        fun restoreForeignProperNames(input: String): String {
            if (sourceForeignNames.isEmpty()) return input
            return Regex("[\\p{L}]+").replace(input) { match ->
                val token = match.value
                val asciiKey = toAsciiKey(token)
                if (asciiKey.length >= 4 && asciiKey in sourceForeignNames) {
                    val hasTurkishSpecific = token.any { it in "çÇğĞöÖşŞüÜ" }
                    if (!hasTurkishSpecific) {
                        asciiKey.replaceFirstChar { it.uppercase(java.util.Locale.ROOT) }
                    } else {
                        token
                    }
                } else {
                    token
                }
            }
        }

        var letterCount = 0
        var upperCount = 0
        for (ch in text) {
            if (ch.isLetter()) {
                letterCount++
                if (ch.isUpperCase()) upperCount++
            }
        }
        val words = text.split(Regex("\\s+")).filter { it.any(Char::isLetter) }
        val wordCount = words.size
        val trimmed = text.trim()
        val isShortShout = !trimmed.contains('.') &&
            wordCount <= 3 &&
            (trimmed.endsWith("!") || trimmed.endsWith("!?") || trimmed.endsWith("?!"))
        if (isShortShout) return text
        if (letterCount < 4 || (wordCount < 2 && letterCount < 10) ||
            upperCount.toFloat() / letterCount.toFloat() < 0.85f
        ) {
            return restoreForeignProperNames(text)
        }

        val acronymPattern = Regex("""\b[A-Z0-9]{2,5}(?:'[A-Z]+)?\b""")
        val acronymMatches = acronymPattern.findAll(text).mapNotNull { m ->
            val core = m.value.substringBefore('\'')
            if (core.length in 2..4 && core in setOf("OK", "HP", "MP", "XP", "TV", "PC", "AI", "IQ", "VIP", "DJ", "KO", "GG", "VS", "ABD", "TR", "AB", "FBI", "CIA", "ATM", "SMS", "GPS", "DNA", "USB", "PDF", "RPG", "MMO")) {
                m.range to m.value
            } else {
                null
            }
        }.toList()

        val lowered = text.lowercase(locale)
        val out = StringBuilder(lowered.length)
        var capitalizeNext = true
        for (idx in lowered.indices) {
            val ch = lowered[idx]
            if (capitalizeNext && ch.isLetter()) {
                out.append(ch.toString().uppercase(locale))
                capitalizeNext = false
            } else {
                out.append(ch)
                if (ch == '.' || ch == '!' || ch == '?' || ch == '\u2026' || ch == '\n') {
                    capitalizeNext = true
                }
            }
        }
        if (acronymMatches.isNotEmpty() && out.length == text.length) {
            for ((range, rawToken) in acronymMatches) {
                val suffixStart = rawToken.indexOf('\'')
                val endCore = if (suffixStart >= 0) range.first + suffixStart else range.last + 1
                for (pos in range.first until endCore) {
                    out.setCharAt(pos, text[pos])
                }
            }
        }
        return restoreForeignProperNames(out.toString())
    }

    private fun convertTurkishChars(text: String): String {
        var str = text
        val map = mapOf(
            'ğ' to 'g', 'Ğ' to 'G',
            'ş' to 's', 'Ş' to 'S',
            'ç' to 'c', 'Ç' to 'C',
            'ı' to 'i', 'İ' to 'I',
            'ö' to 'o', 'Ö' to 'O',
            'ü' to 'u', 'Ü' to 'U'
        )
        map.forEach { (turkish, standard) ->
            str = str.replace(turkish, standard)
        }
        return str
    }
}
