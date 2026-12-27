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
        // Messages containing links MUST be dropped completely
        assertNull(TextProcessor.process("Visit https://example.com right now", opts))
        assertNull(TextProcessor.process("Check www.example.org today", opts))
        assertNull(TextProcessor.process("Join t.me/mygroup now", opts))

        // Emails, phone numbers, invisible chars, digits, and >40-char tokens still filtered
        val raw = "Email a@b.com call +20 100 123 4567\u200B hello world123 http https www " + "x".repeat(45)
        val processed = TextProcessor.process(raw, opts)
        assertNotNull(processed)
        assertEquals("en", processed!!.lang)
        assertEquals(listOf("Email", "call", "hello"), processed.words)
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

    @Test
    fun `decodes single and double encoded html entities and never emits entity artifact words`() {
        val opts = TextProcessor.Options()
        assertEquals("\"hi\" 'there' & ok", TextProcessor.decodeHtmlEntities("&quot;hi&quot; &apos;there&apos; &amp; ok"))
        assertEquals("\"hi\" 'there' '", TextProcessor.decodeHtmlEntities("&amp;quot;hi&amp;quot; &amp;apos;there&amp;apos; &amp;amp;#39;"))
        assertEquals("it's", TextProcessor.decodeHtmlEntities("it&#39;s"))

        val raw = "&quot;hello&quot; world &amp;quot;again&amp;quot; &#39;ok&#39; quot apos amp #39"
        val processed = TextProcessor.process(raw, opts)
        assertNotNull(processed)
        val words = processed!!.words
        assertTrue("Expected hello in $words", words.contains("hello"))
        assertTrue("Expected world in $words", words.contains("world"))
        assertTrue("Expected again in $words", words.contains("again"))
        assertFalse(words.any { it.lowercase() in setOf("quot", "apos", "amp", "#39") })
        assertFalse(words.any { TextProcessor.isHtmlEntityArtifactToken(it) })
        assertFalse(processed.bigrams.any { (a, b) ->
            a.lowercase() in setOf("quot", "apos", "amp", "#39") ||
                b.lowercase() in setOf("quot", "apos", "amp", "#39")
        })
    }

    @Test
    fun `drops system and service messages in English and Arabic while keeping normal chat`() {
        val opts = TextProcessor.Options()
        val systemMessages = listOf(
            "User changed name from Alice to Bob",
            "User 6089024441 changed name from A to B",
            "Alice joined the group",
            "Bob left the group",
            "Alice pinned a message",
            "Alice changed the group name to Friends",
            "Messages and calls are end-to-end encrypted.",
            "قام المستخدم بتغيير الاسم",
            "تمت إضافة أحمد إلى المجموعة",
            "غادر علي المجموعة",
            "تم تثبيت رسالة"
        )
        for (msg in systemMessages) {
            assertTrue("Expected system filter to catch: $msg", TextProcessor.isSystemMessage(msg))
            assertNull("System message must not be trained: $msg", TextProcessor.process(msg, opts))
        }
        assertFalse(TextProcessor.isSystemMessage("Alice changed her mind about lunch"))
        val normal = TextProcessor.process("Alice and Bob talked about lunch", opts)
        assertNotNull(normal)
        assertEquals("en", normal!!.lang)
        assertTrue(normal.words.containsAll(listOf("Alice", "and", "Bob", "talked")))
    }

    @Test
    fun `tokenization keeps only words in the detected language script`() {
        val opts = TextProcessor.Options()
        val en = TextProcessor.process("hello مرحبا world كتاب", opts)
        assertNotNull(en)
        assertEquals("en", en!!.lang)
        assertEquals(listOf("hello", "world"), en.words)
        assertTrue(en.words.all { w -> w.all { it.isLetter() && TextProcessor.isLatinLetter(it) } })
        assertTrue(en.bigrams.none { (a, b) -> a.any { TextProcessor.isArabicLetter(it) } || b.any { TextProcessor.isArabicLetter(it) } })

        val ar = TextProcessor.process("مرحبا hello بالعالم world", opts)
        assertNotNull(ar)
        assertEquals("ar", ar!!.lang)
        assertEquals(listOf("مرحبا", "بالعالم"), ar.words)
        assertTrue(ar.words.all { w -> w.any { TextProcessor.isArabicLetter(it) } && !TextProcessor.hasWrongScript("ar", w) })

        assertFalse(TextProcessor.isWordInLangScript("en", "مرحبا"))
        assertFalse(TextProcessor.isWordInLangScript("ar", "hello"))
        assertTrue(TextProcessor.hasWrongScript("en", "مرحبا"))
        assertTrue(TextProcessor.hasWrongScript("ar", "hello"))
        assertFalse(TextProcessor.hasWrongScript("en", "hello"))
        assertFalse(TextProcessor.hasWrongScript("ar", "مرحبا"))
        // Digits/punctuation inside range boundaries are not Arabic letters
        assertFalse(TextProcessor.isArabicLetter('١'))
        assertFalse(TextProcessor.isArabicLetter('،'))
        assertFalse(TextProcessor.isLatinLetter('×'))
    }
}
