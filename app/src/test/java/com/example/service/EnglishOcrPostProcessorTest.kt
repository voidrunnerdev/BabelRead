package com.example.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.FloatBuffer

class EnglishOcrPostProcessorTest {

    private lateinit var processor: EnglishOcrPostProcessor

    @Before
    fun setUp() {
        val dictFile = File("src/main/assets/models/en_ocr_freq_dict.txt")
        assertTrue("Expected en_ocr_freq_dict.txt asset to exist at ${dictFile.absolutePath}", dictFile.exists())
        val map = HashMap<String, Int>(32_768)
        dictFile.forEachLine(Charsets.UTF_8) { rawLine ->
            val trimmed = rawLine.trimStart('\uFEFF').trim()
            val sep = trimmed.indexOf(' ')
            if (sep > 0 && sep < trimmed.length - 1) {
                val word = trimmed.substring(0, sep)
                val freq = trimmed.substring(sep + 1).toIntOrNull()
                if (freq != null && freq > 0) {
                    map[word] = freq
                }
            }
        }
        processor = EnglishOcrPostProcessor(map)
    }

    @Test
    fun fixesMixedDigitLetterMangaConfusions() {
        assertEquals("GOOD", processor.postCorrectLine("60OD"))
        assertEquals("GOOD", processor.postCorrectLine("G00D"))
        assertEquals("DON'T MOVE!", processor.postCorrectLine("D0N'T M0VE!"))
        assertEquals("IT'S SO GOOD...", processor.postCorrectLine("1T'S 50 GOOD..."))
        assertEquals("ARE YOU SURE?", processor.postCorrectLine("ARE YOU 5URE?"))
        assertEquals("HELLO WORLD", processor.postCorrectLine("H3LLO W0RLD"))
    }

    @Test
    fun fixesVisualConfusionsAndMissingThinLetters() {
        assertEquals("USING WIGS", processor.postCorrectLine("LSING WIGS"))
        assertEquals("UNBELIEVABLE!", processor.postCorrectLine("UNBELEVABLE!"))
        assertEquals("IMPOSSIBLE!", processor.postCorrectLine("IMPOSSBLE!"))
        assertEquals("SO GOOD...", processor.postCorrectLine("50 GOOD..."))
        assertEquals("I THINK SO", processor.postCorrectLine("1 THINK SO"))
    }

    @Test
    fun fixesMultiCharLigatureConfusions() {
        assertEquals("MORNING", processor.postCorrectLine("MORN1NG"))
        assertEquals("MODERN", processor.postCorrectLine("rnodern").uppercase())
        assertEquals("CLOUD", processor.postCorrectLine("CLOUCL"))
        assertEquals("UNBELIEVABLE!", processor.postCorrectLine("UNBEUEVABLE!"))
        assertEquals("Regarding", processor.postCorrectLine("Reqardinq"))
        assertEquals("BODY AND", processor.postCorrectLine("BODYAND"))
        assertEquals("BOTH MY", processor.postCorrectLine("BOTHMY"))
    }

    @Test
    fun preservesRealNumbersOrdinalsUnitsCodesAndProperNames() {
        assertEquals("100% 3RD YEAR", processor.postCorrectLine("100% 3RD YEAR"))
        assertEquals("50 YEN", processor.postCorrectLine("50 YEN"))
        assertEquals("50kg", processor.postCorrectLine("50kg"))
        assertEquals("24/7", processor.postCorrectLine("24/7"))
        assertEquals("A1 3D 4K", processor.postCorrectLine("A1 3D 4K"))
        assertEquals("1ST 2ND 3RD 4TH", processor.postCorrectLine("1ST 2ND 3RD 4TH"))
        assertEquals("Higuchi", processor.postCorrectLine("Higuchi"))
        assertEquals("Makino", processor.postCorrectLine("Makino"))
        assertEquals("Reikaen", processor.postCorrectLine("Reikaen"))
        assertEquals("Lilliana", processor.postCorrectLine("Lilliana"))
        assertEquals("NOOOO!", processor.postCorrectLine("NOOOO!"))
    }

    @Test
    fun ctcBeamSearchResolvesCloseProbabilitiesToEnglishWord() {
        // Mini dictionary: 1='6', 2='G', 3='0', 4='O', 5='D' (blank=0)
        val dict = listOf("6", "G", "0", "O", "D")
        val classCount = dict.size + 2 // blank + dict + space
        // Timesteps:
        // t=0: '6'=0.48, 'G'=0.45, blank=0.07  (greedy picks '6')
        // t=1: '0'=0.47, 'O'=0.46, blank=0.07  (greedy picks '0')
        // t=2: blank=0.98
        // t=3: 'O'=0.90, blank=0.10
        // t=4: 'D'=0.92, blank=0.08
        val timesteps = 5
        val probs = FloatArray(timesteps * classCount) { 0f }
        // t=0
        probs[0 * classCount + 0] = 0.07f
        probs[0 * classCount + 1] = 0.48f // 6
        probs[0 * classCount + 2] = 0.45f // G
        // t=1
        probs[1 * classCount + 0] = 0.07f
        probs[1 * classCount + 3] = 0.47f // 0
        probs[1 * classCount + 4] = 0.46f // O
        // t=2
        probs[2 * classCount + 0] = 0.98f // blank separating O and O
        // t=3
        probs[3 * classCount + 0] = 0.10f
        probs[3 * classCount + 4] = 0.90f // O
        // t=4
        probs[4 * classCount + 0] = 0.08f
        probs[4 * classCount + 5] = 0.92f // D

        val result = processor.decodeCtcBeamSearch(FloatBuffer.wrap(probs), timesteps, classCount, dict)
        assertEquals("GOOD", result.text)
        assertTrue("Expected positive calibrated confidence, got ${result.confidence}", result.confidence > 0.5f)
    }
}
