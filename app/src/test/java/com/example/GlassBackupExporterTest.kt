package com.example

import com.example.data.ImportedFileEntity
import com.example.engine.export.GlassBackupExporter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream

class GlassBackupExporterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `exports glass-keyboard-backup format with user-only messages norm keys and start marker`() {
        val waFile = tmp.newFile("wa.txt")
        waFile.writeText(
            """
            12/20/26, 4:01 PM - Omar: أَنَا تمام
            12/20/26, 4:02 PM - Omar: أَنَا تمام
            12/20/26, 4:03 PM - Omar: أَنَا تمام
            12/20/26, 4:04 PM - Omar: أَنَا تمام
            12/20/26, 4:05 PM - Omar: إنَّ شاء الله
            12/20/26, 4:06 PM - Omar: See You Soon
            12/20/26, 4:07 PM - Omar: Check https://spam.example.com now
            12/20/26, 4:08 PM - PromoBot: Buy cheap secretword today
            12/20/26, 4:09 PM - Ali: anotherbotword hello
            12/20/26, 4:10 PM - Omar: one two three four five six seven
            12/20/26, 4:11 PM - Omar: one two three four five six seven
            12/20/26, 4:12 PM - Omar: one two three four five six seven
            12/20/26, 4:13 PM - Omar: one two three four five six seven
            """.trimIndent(),
            Charsets.UTF_8
        )

        val excludedFile = tmp.newFile("excluded.txt")
        excludedFile.writeText("excludedonlyword alpha\n", Charsets.UTF_8)

        val files = listOf(
            ImportedFileEntity(
                id = 1L,
                fileName = "wa.txt",
                storedPath = waFile.absolutePath,
                sizeBytes = waFile.length(),
                format = "whatsapp_txt",
                encoding = "UTF-8",
                status = "done"
            ),
            ImportedFileEntity(
                id = 2L,
                fileName = "excluded.txt",
                storedPath = excludedFile.absolutePath,
                sizeBytes = excludedFile.length(),
                format = "plain_txt",
                encoding = "UTF-8",
                status = "done"
            )
        )

        val out = ByteArrayOutputStream()
        val summary = GlassBackupExporter.export(
            output = out,
            files = files,
            mySenders = setOf("Omar"),
            excludedFileIds = setOf(2L),
            keepDiacritics = true
        )

        val text = out.toString(Charsets.UTF_8.name())
        val sections = parseSections(text)
        assertEquals("#glass-keyboard-backup 1", text.lineSequence().first())

        // User-only & no link spam & no excluded file
        assertFalse(text.contains("secretword"))
        assertFalse(text.contains("anotherbotword"))
        assertFalse(text.contains("excludedonlyword"))
        assertFalse(text.contains("spam.example.com"))

        // Short reply ("أَنَا تمام") repeated 4 times by me keeps its real frequency (4)
        val learnedAr = sections.getValue("learned_ar.tsv").associate { val p = it.split('\t'); p[0] to p[1].toInt() }
        assertEquals(4, learnedAr["أَنَا"])
        assertEquals(4, learnedAr["تمام"])

        // Long message (>5 words) capped at 3
        val learnedEn = sections.getValue("learned_en.tsv").associate { val p = it.split('\t'); p[0] to p[1].toInt() }
        assertEquals(3, learnedEn["seven"])

        // Bigrams use ^ sentence-start marker and Norm.of() for prev, keeping target word as typed
        val bigramAr = sections.getValue("bigram_ar.tsv")
        assertTrue(bigramAr.contains("^\tأَنَا\t4"))
        assertTrue(bigramAr.contains("انا\tتمام\t4"))
        assertTrue(bigramAr.contains("ان\tشاء\t1"))

        val bigramEn = sections.getValue("bigram_en.tsv")
        assertTrue(bigramEn.contains("^\tSee\t1"))
        assertTrue(bigramEn.contains("see\tYou\t1"))

        // Trigrams use "norm(prev2) norm(prev)\tword\tcount"
        val trigramAr = sections.getValue("trigram_ar.tsv")
        assertTrue(trigramAr.contains("ان شاء\tالله\t1"))
        val trigramEn = sections.getValue("trigram_en.tsv")
        assertTrue(trigramEn.contains("see you\tSoon\t1"))

        assertEquals(6, summary.sectionCount)
        assertEquals(9, summary.messagesUsed) // 4 short AR + 1 AR + 1 EN + 3 capped long EN
    }

    @Test
    fun `caps learned words at 20000 per language keeping highest frequency entries`() {
        // Generate 20,050 unique valid alpha-only English words (a..z combinations)
        val file = tmp.newFile("vocab.txt")
        val sb = StringBuilder()
        fun encodeAlpha(n: Int): String {
            var x = n
            val chars = CharArray(5)
            for (i in 4 downTo 0) {
                chars[i] = ('a' + (x % 26))
                x /= 26
            }
            return String(chars)
        }
        // First 20,000 words appear in repeated-or-higher count, last 50 appear once
        val topWord = encodeAlpha(20_049)
        for (i in 0 until 20_049) {
            sb.append(encodeAlpha(i)).append("\n")
        }
        // Make topWord appear 4 times (short 1-word reply -> all 4 kept!)
        repeat(4) { sb.append(topWord).append("\n") }
        file.writeText(sb.toString(), Charsets.UTF_8)

        val entity = ImportedFileEntity(
            id = 1L,
            fileName = "vocab.txt",
            storedPath = file.absolutePath,
            sizeBytes = file.length(),
            format = "plain_txt",
            encoding = "UTF-8",
            status = "done"
        )
        val out = ByteArrayOutputStream()
        val summary = GlassBackupExporter.export(
            output = out,
            files = listOf(entity),
            mySenders = null
        )
        val sections = parseSections(out.toString(Charsets.UTF_8.name()))
        val learnedEn = sections.getValue("learned_en.tsv")
        assertEquals(20_000, summary.enWords)
        assertEquals(20_000, learnedEn.size)
        assertEquals("$topWord\t4", learnedEn.first())
    }

    private fun parseSections(text: String): Map<String, List<String>> {
        val map = LinkedHashMap<String, MutableList<String>>()
        var current: MutableList<String>? = null
        for (line in text.lineSequence()) {
            if (line.startsWith("#") || line.isBlank()) continue
            if (line.startsWith("@@ ")) {
                val name = line.removePrefix("@@ ").trim()
                current = ArrayList()
                map[name] = current
            } else {
                current?.add(line)
            }
        }
        return map
    }
}
