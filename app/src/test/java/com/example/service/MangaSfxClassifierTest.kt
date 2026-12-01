package com.example.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class MangaSfxClassifierTest {

    private lateinit var lexicon: EnglishOcrPostProcessor

    @Before
    fun setUp() {
        val dictFile = File("src/main/assets/models/en_ocr_freq_dict.txt")
        assertTrue("Expected en_ocr_freq_dict.txt to exist", dictFile.exists())
        val map = HashMap<String, Int>(32_768)
        dictFile.forEachLine(Charsets.UTF_8) { raw ->
            val trimmed = raw.trimStart('\uFEFF').trim()
            val sep = trimmed.indexOf(' ')
            if (sep > 0 && sep < trimmed.length - 1) {
                val freq = trimmed.substring(sep + 1).toIntOrNull()
                if (freq != null && freq > 0) map[trimmed.substring(0, sep)] = freq
            }
        }
        lexicon = EnglishOcrPostProcessor(map)
    }

    private fun isSfx(text: String, isBubble: Boolean = false): Boolean =
        MangaSfxClassifier.isLikelySoundEffect(
            text = text,
            isBubble = isBubble,
            isKnownEnglishWord = { lexicon.isKnownEnglishWord(it) }
        )

    @Test
    fun keepsGenuineFreeTextDialogue() {
        val dialogues = listOf(
            "BOTH MY BODY AND SOUL!",
            "I WON'T LET YOU GO!",
            "WAIT FOR ME!",
            "NO WAY!!",
            "ARE YOU SERIOUS?",
            "HOW COULD THIS HAPPEN...",
            "SAVE THIS LAGGARD~",
            "DON'T LOOK BACK!",
            "WHAT IS THAT THING?!",
            "UNBELIEVABLE!",
            "3RD YEAR - REIKAEN MATSURI",
            "3RD YEAR - MAKINO LILLIANA",
            "3RD YEAR - HIGUCHI MIDORI",
            "NOTES: PREGNANT",
            "NOTES:PREGNANT",
            "絶対に許さない！",
            "そんなことないよ"
        )
        for (line in dialogues) {
            assertFalse("Expected free-text dialogue to be KEPT: '$line'", isSfx(line, isBubble = false))
        }
    }

    @Test
    fun rejectsEnglishAndStylizedMangaSfx() {
        val sfxList = listOf(
            "BAM!",
            "BOOOOM!!",
            "THUD",
            "THUMP THUMP",
            "BA-DUMP",
            "WHOOOOSH",
            "SWISH",
            "SPLAT",
            "CRACK!",
            "KRA-KOOM",
            "SHING!",
            "RUSTLE...",
            "GASP",
            "GLARE",
            "STARE...",
            "ZAP!",
            "FWOOM",
            "GRRRRR",
            "BZZZT",
            "STEP STEP",
            "TAP-TAP",
            "DRIP-DROP",
            "SFX",
            "KRAKK",
            "ZVRRT"
        )
        for (sfx in sfxList) {
            assertTrue("Expected SFX to be REJECTED: '$sfx'", isSfx(sfx, isBubble = false))
        }
    }

    @Test
    fun rejectsJapanesePureKanaSfx() {
        val jpSfx = listOf("ドンッ", "ゴゴゴゴ", "ドキドキ", "バシッ", "ザワザワ", "パチッ")
        for (sfx in jpSfx) {
            assertTrue("Expected Japanese SFX to be REJECTED: '$sfx'", isSfx(sfx, isBubble = false))
        }
    }

    @Test
    fun neverRejectsInsideSpeechBubbles() {
        assertFalse(isSfx("GASP!", isBubble = true))
        assertFalse(isSfx("SIGH...", isBubble = true))
        assertFalse(isSfx("BAM!", isBubble = true))
        assertFalse(isSfx("ドキドキ", isBubble = true))
    }
}
