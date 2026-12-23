package com.example

import com.example.engine.export.DictionaryPatcher
import com.example.engine.export.ExportManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DictionaryPatcherAndExportTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `patcher applies separate trained map cleanly to real Dictionary_kt and is byte-identical on rerun`() {
        val realDictFile = File("public/assets/aistudio/Dictionary_d0fcb6c0.kt")
            .takeIf { it.isFile } ?: File("../public/assets/aistudio/Dictionary_d0fcb6c0.kt")
        assertTrue("Expected real Dictionary_d0fcb6c0.kt fixture at ${realDictFile.absolutePath}", realDictFile.isFile)
        val original = realDictFile.readText(Charsets.UTF_8)

        val first = DictionaryPatcher.patch(original)
        assertFalse(first.alreadyPatched)
        assertEquals(14, first.appliedHunks)
        assertTrue(first.patchedSource.contains(DictionaryPatcher.PATCH_MARKER))
        assertTrue(first.patchedSource.contains("private val trained = java.util.concurrent.ConcurrentHashMap<String, Int>()"))
        assertTrue(first.patchedSource.contains("assets/trained_\$lang.tsv"))
        assertTrue(first.patchedSource.contains("private fun wordCount(w: String): Int = maxOf(learned[w] ?: 0, trained[w] ?: 0)"))
        // Confirm save(), clearLearned(), trimLearned(), and learnedWords() do NOT write or touch trained
        assertTrue(first.unifiedDiff.startsWith("--- a/Dictionary.kt\n+++ b/Dictionary.kt\n"))
        assertFalse(first.unifiedDiff.contains("writeAtomic(learnedFile, snap.trained"))
        assertFalse(first.unifiedDiff.contains("trimLearned()"))
        assertFalse(first.unifiedDiff.contains("learnedWords()"))

        // Second pass MUST be completely idempotent (byte-identical)
        val second = DictionaryPatcher.patch(first.patchedSource)
        assertTrue(second.alreadyPatched)
        assertEquals(0, second.appliedHunks)
        assertEquals(first.patchedSource, second.patchedSource)
    }

    @Test
    fun `ExportManager produces clean round-trip ZIP with manifest, TSVs, patched Dictionary and diff`() {
        val trainedDir = tmp.newFolder("export_trained")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        File(trainedDir, "seed_en.tsv").writeText("hello\tworld\t10\ngood\tmorning\t5\n")
        val realDictFile = File("public/assets/aistudio/Dictionary_d0fcb6c0.kt")
            .takeIf { it.isFile } ?: File("../public/assets/aistudio/Dictionary_d0fcb6c0.kt")

        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(bos, trainedDir, realDictFile)
        assertTrue("assets/trained_en.tsv" in summary.entryNames)
        assertTrue("assets/seed_en.tsv" in summary.entryNames)
        assertTrue("patched/Dictionary.kt" in summary.entryNames)
        assertTrue("patches/Dictionary.kt.diff" in summary.entryNames)
        assertTrue("manifest.json" in summary.entryNames)
        assertEquals(14, summary.patchAppliedHunks)

        val entries = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bos.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        assertEquals("hello\tworld\t10\ngood\tmorning\t5\n", entries["assets/seed_en.tsv"])
        assertEquals("custom\t3\n", entries["assets/trained_en.tsv"])
        assertTrue(entries["manifest.json"]!!.contains("\"separateTrainedMap\": true"))
        assertTrue(entries["patched/Dictionary.kt"]!!.contains(DictionaryPatcher.PATCH_MARKER))
    }
}
