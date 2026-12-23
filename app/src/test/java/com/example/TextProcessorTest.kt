package com.example

import com.example.engine.processing.TextProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TextProcessorTest {
    @Test
    fun `cleans urls emails phones invisible chars and rejects invalid words`() {
        val opts = TextProcessor.Options(cleanText = true, removeEmpty = true, keepDiacritics = true)
        val raw = "Visit https://example.com or email a@b.com call +20 100 123 4567\u200B hello world123 " + "x".repeat(45)
        val processed = TextProcessor.process(raw, opts)
        assertNotNull(processed)
        assertEquals("en", processed!!.lang)
        assertEquals(listOf("Visit", "or", "email", "call", "hello"), processed.words)
    }

    @Test
    fun `keepDiacritics preserves diacritics in target words while stripping in context keys`() {
        val msg = "مَرْحَبًا بِكُم"
        val keep = TextProcessor.process(msg, TextProcessor.Options(keepDiacritics = true))!!
        assertEquals("ar", keep.lang)
        assertEquals(listOf("مَرْحَبًا", "بِكُم"), keep.words)
        // Context key of second bigram MUST be normalized (diacritics stripped)
        assertEquals("^" to "مَرْحَبًا", keep.bigrams[0])
        assertEquals("مرحبا" to "بِكُم", keep.bigrams[1])

        val strip = TextProcessor.process(msg, TextProcessor.Options(keepDiacritics = false))!!
        assertEquals(listOf("مرحبا", "بكم"), strip.words)
        assertEquals("مرحبا" to "بكم", strip.bigrams[1])
    }

    @Test
    fun `empty or symbol-only messages return null and holdout split is roughly five percent`() {
        assertNull(TextProcessor.process("   12345  https://a.com ", TextProcessor.Options()))
        assertFalse(TextProcessor.isValidWord("abc1"))
        assertFalse(TextProcessor.isValidWord("a".repeat(41)))
        assertFalse(TextProcessor.isValidWord("bad\tword"))

        var holdoutCount = 0
        val total = 4_000
        for (i in 0 until total) {
            val p = TextProcessor.process("sample sentence number $i alpha beta", TextProcessor.Options())!!
            if (p.isHoldout) holdoutCount++
        }
        // Expect around 200 (5%) — allow reasonable hash spread
        assertTrue("Holdout count $holdoutCount out of range", holdoutCount in 140..260)
    }
}
