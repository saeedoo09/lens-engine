package com.example

import com.example.engine.export.DictionaryPatcher
import com.example.engine.export.ExportManager
import com.example.engine.train.QualityItem
import com.example.engine.train.QualityReport
import com.example.engine.train.QualityStatus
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

    private fun loadFixtureText(): String {
        val stream = javaClass.classLoader!!.getResourceAsStream("Dictionary_fixture.kt.txt")
        assertTrue("Expected Dictionary_fixture.kt.txt in test resources", stream != null)
        return stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    @Test
    fun `patcher applies separate trained map cleanly to real Dictionary_kt and is byte-identical on rerun`() {
        val original = loadFixtureText()

        val first = DictionaryPatcher.patch(original)
        assertFalse(first.alreadyPatched)
        assertEquals(DictionaryPatcher.EXPECTED_HUNKS, first.appliedHunks)
        assertTrue(first.patchedSource.contains(DictionaryPatcher.PATCH_MARKER))
        assertTrue(first.patchedSource.contains("private val trained = java.util.concurrent.ConcurrentHashMap<String, Int>()"))
        assertTrue(first.patchedSource.contains("assets/trained_\$lang.tsv"))
        assertTrue(first.patchedSource.contains("private fun wordCount(w: String): Int = maxOf(learned[w] ?: 0, trained[w] ?: 0)"))
        assertTrue(first.patchedSource.contains("!learned.containsKey(w)"))
        assertFalse(first.patchedSource.contains("w !in learned"))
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
    fun `R2 strict mode throws UnsupportedDictionaryException when one hunk fails to match`() {
        val mutated = loadFixtureText().replace(
            "return (learned[word] ?: 0) > 0",
            "return (learned[word] ?: 0) >= 1 /* drifted */"
        )
        try {
            DictionaryPatcher.patch(mutated, strict = true)
            org.junit.Assert.fail("Expected UnsupportedDictionaryException for partial match")
        } catch (e: DictionaryPatcher.UnsupportedDictionaryException) {
            assertEquals(13, e.appliedHunks)
            assertEquals(DictionaryPatcher.EXPECTED_HUNKS, e.expectedHunks)
        }
    }

    @Test
    fun `R2 partial or fake PATCH_MARKER without required snippets throws UnsupportedDictionaryException`() {
        val fake = "class Dictionary {\n    ${DictionaryPatcher.PATCH_MARKER}\n}\n"
        try {
            DictionaryPatcher.patch(fake, strict = true)
            org.junit.Assert.fail("Expected UnsupportedDictionaryException for fake/partial marker")
        } catch (e: DictionaryPatcher.UnsupportedDictionaryException) {
            assertEquals(0, e.appliedHunks)
            assertEquals(DictionaryPatcher.EXPECTED_HUNKS, e.expectedHunks)
        }
    }

    @Test
    fun `R2 ExportManager rejects unsupported Dictionary_kt strictly`() {
        val trainedDir = tmp.newFolder("export_bad_dict")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val badDict = File(tmp.root, "BadDictionary.kt").apply {
            writeText("class Dictionary { fun unrelated() = Unit }")
        }
        try {
            ExportManager.writeExportZip(ByteArrayOutputStream(), trainedDir, badDict, allowQualityOverride = true)
            org.junit.Assert.fail("Expected UnsupportedDictionaryException from ExportManager")
        } catch (e: DictionaryPatcher.UnsupportedDictionaryException) {
            assertEquals(0, e.appliedHunks)
            assertEquals(DictionaryPatcher.EXPECTED_HUNKS, e.expectedHunks)
        }
    }

    @Test
    fun `R10 ExportManager records hasPatchedDictionary false when dictionaryFile is null`() {
        val trainedDir = tmp.newFolder("export_no_dict")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(bos, trainedDir, dictionaryFile = null, allowQualityOverride = true)
        assertFalse(summary.hasPatchedDictionary)
        assertEquals(0, summary.patchAppliedHunks)
        assertFalse("patched/Dictionary.kt" in summary.entryNames)

        val entries = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bos.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        val manifest = entries["manifest.json"]!!
        assertTrue(manifest.contains("\"hasPatchedDictionary\": false"))
        assertTrue(manifest.contains("\"capMode\": \"new_per_language\""))
        assertTrue(manifest.contains("\"ngramScaling\": \"seed_relative\""))
        assertTrue(manifest.contains("\"qualityGatePassed\": false"))
        assertTrue(manifest.contains("\"qualityOverrideApplied\": true"))
    }

    @Test
    fun `ExportManager produces clean round-trip ZIP with manifest, TSVs, patched Dictionary and diff`() {
        val trainedDir = tmp.newFolder("export_trained")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        File(trainedDir, "seed_en.tsv").writeText("hello\tworld\t10\ngood\tmorning\t5\n")
        val dictFile = File(tmp.root, "Dictionary_fixture.kt").apply {
            writeText(loadFixtureText(), Charsets.UTF_8)
        }

        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(bos, trainedDir, dictFile, allowQualityOverride = true)
        assertTrue(summary.hasPatchedDictionary)
        assertTrue("assets/trained_en.tsv" in summary.entryNames)
        assertTrue("assets/seed_en.tsv" in summary.entryNames)
        assertTrue("patched/Dictionary.kt" in summary.entryNames)
        assertTrue("patches/Dictionary.kt.diff" in summary.entryNames)
        assertTrue("manifest.json" in summary.entryNames)
        assertEquals(DictionaryPatcher.EXPECTED_HUNKS, summary.patchAppliedHunks)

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
        assertTrue(entries["manifest.json"]!!.contains("\"hasPatchedDictionary\": true"))
        assertTrue(entries["manifest.json"]!!.contains("\"alreadyPatchedDictionary\": false"))
        assertTrue(entries["patched/Dictionary.kt"]!!.contains(DictionaryPatcher.PATCH_MARKER))
    }

    @Test
    fun `L3 ExportManager records alreadyPatchedDictionary true for already-patched Dictionary_kt`() {
        val trainedDir = tmp.newFolder("export_already_patched")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val patchedSource = DictionaryPatcher.patch(loadFixtureText()).patchedSource
        val patchedDict = File(tmp.root, "AlreadyPatched.kt").apply {
            writeText(patchedSource, Charsets.UTF_8)
        }

        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(bos, trainedDir, patchedDict, allowQualityOverride = true)
        assertTrue(summary.hasPatchedDictionary)
        assertTrue(summary.alreadyPatchedDictionary)
        assertEquals(0, summary.patchAppliedHunks)
        assertTrue("patched/Dictionary.kt" in summary.entryNames)
        assertFalse("patches/Dictionary.kt.diff" in summary.entryNames)

        val entries = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bos.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        val manifest = entries["manifest.json"]!!
        assertTrue(manifest.contains("\"hasPatchedDictionary\": true"))
        assertTrue(manifest.contains("\"alreadyPatchedDictionary\": true"))
    }

    private fun reportWith(status: String, count: Int = 0): QualityReport = QualityReport(
        generatedAt = "2026-01-01 00:00",
        items = listOf(
            QualityItem(
                id = "quality_check",
                status = status,
                summary = "synthetic test report",
                count = count,
                examples = if (count > 0) listOf("offending example") else emptyList()
            )
        )
    )

    private fun unzipEntries(bytes: ByteArray): Map<String, String> {
        val entries = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entries[e.name] = zis.readBytes().toString(Charsets.UTF_8)
                zis.closeEntry()
            }
        }
        return entries
    }

    @Test
    fun `quality gate blocks export when report is missing, failed, or not run unless explicitly overridden`() {
        val trainedDir = tmp.newFolder("export_gate")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val reports = listOf(
            null,
            reportWith(QualityStatus.FAIL, count = 2),
            reportWith(QualityStatus.NOT_RUN, count = 0)
        )
        for (report in reports) {
            try {
                ExportManager.writeExportZip(
                    ByteArrayOutputStream(),
                    trainedDir,
                    dictionaryFile = null,
                    qualityReport = report
                )
                org.junit.Assert.fail("Expected QualityGateException for report=$report")
            } catch (e: ExportManager.QualityGateException) {
                assertEquals(report?.failedCount ?: 0, e.qualityReport?.failedCount ?: 0)
                assertEquals(report?.notRunCount ?: 0, e.qualityReport?.notRunCount ?: 0)
            }
        }
    }

    @Test
    fun `explicit export anyway override writes manifest flags and does not claim the gate passed`() {
        val trainedDir = tmp.newFolder("export_override")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val failed = reportWith(QualityStatus.FAIL, count = 1)
        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(
            bos,
            trainedDir,
            dictionaryFile = null,
            qualityReport = failed,
            allowQualityOverride = true
        )
        assertTrue("manifest.json" in summary.entryNames)
        val manifest = unzipEntries(bos.toByteArray())["manifest.json"]!!
        assertTrue(manifest.contains("\"qualityGatePassed\": false"))
        assertTrue(manifest.contains("\"qualityOverrideApplied\": true"))
        assertTrue(manifest.contains("\"capMode\": \"new_per_language\""))
        assertTrue(manifest.contains("\"status\": \"fail\""))
        assertTrue(manifest.contains("\"summary\": \"synthetic test report\""))
    }

    @Test
    fun `passing quality report allows normal export and embeds the report and NEW cap mode in manifest`() {
        val trainedDir = tmp.newFolder("export_quality_pass")
        File(trainedDir, "trained_en.tsv").writeText("custom\t3\n")
        val passing = reportWith(QualityStatus.PASS, count = 0)
        val bos = ByteArrayOutputStream()
        val summary = ExportManager.writeExportZip(
            bos,
            trainedDir,
            dictionaryFile = null,
            qualityReport = passing
        )
        assertTrue("manifest.json" in summary.entryNames)
        val manifest = unzipEntries(bos.toByteArray())["manifest.json"]!!
        assertTrue(manifest.contains("\"qualityGatePassed\": true"))
        assertTrue(manifest.contains("\"qualityOverrideApplied\": false"))
        assertTrue(manifest.contains("\"capMode\": \"new_per_language\""))
        assertTrue(manifest.contains("\"status\": \"pass\""))
    }
}
