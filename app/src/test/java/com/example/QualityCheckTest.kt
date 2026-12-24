package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.export.DictionaryPatcher
import com.example.engine.export.ExportManager
import com.example.engine.lens.LexBuilder
import com.example.engine.port.EnginePort
import com.example.engine.processing.TextProcessor
import com.example.engine.train.BackupManager
import com.example.engine.train.QualityCheckEngine
import com.example.engine.train.QualityItem
import com.example.engine.train.QualityReport
import com.example.engine.train.QualityStatus
import com.example.engine.train.TrainingCaps
import com.example.engine.train.TrainingEngine
import com.example.engine.train.TrainingEngine.LangSummary
import com.example.engine.train.TrainingEngine.TrainingResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class QualityCheckTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private data class Base(
        val dir: File,
        val dict: File,
        val result: TrainingResult,
        val originalSeed: Map<String, List<String>>
    ) {
        fun request(
            result: TrainingResult = this.result,
            dict: File? = this.dict,
            systemSkipped: Map<String, Int> = emptyMap(),
            langs: List<String> = listOf("en", "ar")
        ) = QualityCheckEngine.Request(
            trainedDir = dir,
            langs = langs,
            originalSeedLines = originalSeed,
            trainingResult = result,
            systemSkippedByFile = systemSkipped,
            dictionaryFile = dict,
            generatedAt = "2026-01-01 00:00"
        )
    }

    private fun loadFixtureText(): String {
        val stream = javaClass.classLoader!!.getResourceAsStream("Dictionary_fixture.kt.txt")
        assertTrue("Expected Dictionary_fixture.kt.txt in test resources", stream != null)
        return stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() }
    }

    private fun createBase(): Base {
        val dir = tmp.newFolder()
        val enOrig = listOf("hello\tworld\t10", "see\tyou\tthere\t7")
        val arOrig = listOf("صباح\tالخير\t12", "يوم\tجديد\tسعيد\t6")
        File(dir, "seed_en.tsv").writeText(
            (enOrig + listOf("good\tmorning\t10", "see\tyou\tsoon\t7")).joinToString("\n") + "\n",
            Charsets.UTF_8
        )
        File(dir, "seed_ar.tsv").writeText(
            (arOrig + listOf("مساء\tالخير\t12", "يوم\tجديد\tجميل\t6")).joinToString("\n") + "\n",
            Charsets.UTF_8
        )
        File(dir, "trained_en.tsv").writeText("good\t3\nmorning\t4\n", Charsets.UTF_8)
        File(dir, "trained_ar.tsv").writeText("مساء\t3\nجميل\t4\n", Charsets.UTF_8)

        val enSummary = LangSummary(
            lang = "en",
            trainedWords = 2,
            originalSeedLines = enOrig.size,
            bigramsAdded = 1,
            trigramsAdded = 1,
            trainedBytes = 0,
            seedBytes = 0,
            loadMs = 0,
            heapDeltaBytes = 0,
            evalBefore = EnginePort.EvalResult(3, 1, 2),
            evalAfter = EnginePort.EvalResult(3, 2, 3),
            holdoutTotalForLang = 3
        )
        val arSummary = LangSummary(
            lang = "ar",
            trainedWords = 2,
            originalSeedLines = arOrig.size,
            bigramsAdded = 1,
            trigramsAdded = 1,
            trainedBytes = 0,
            seedBytes = 0,
            loadMs = 0,
            heapDeltaBytes = 0,
            evalBefore = EnginePort.EvalResult(2, 1, 1),
            evalAfter = EnginePort.EvalResult(2, 1, 2),
            holdoutTotalForLang = 2
        )
        val originalSeed = mapOf("en" to enOrig, "ar" to arOrig)
        val result = TrainingResult(
            dryRun = false,
            dateLabel = "2026-01-01 00:00",
            wordsAdded = 4,
            bigramsAdded = 2,
            trigramsAdded = 2,
            backupId = "backup",
            totalEvalBefore = EnginePort.EvalResult(5, 2, 3),
            totalEvalAfter = EnginePort.EvalResult(5, 3, 5),
            totalHoldoutAvailable = 5,
            totalLoadMs = 0,
            totalHeapDeltaBytes = 0,
            perLang = listOf(enSummary, arSummary),
            originalSeedLines = originalSeed
        )
        val dict = File(tmp.root, "Dictionary_${dir.name}.kt").apply { writeText(loadFixtureText(), Charsets.UTF_8) }
        return Base(dir, dict, result, originalSeed)
    }

    private fun TrainingResult.withUpdated(summary: LangSummary): TrainingResult {
        val updated = perLang.map { if (it.lang == summary.lang) summary else it }
        return copy(
            perLang = updated,
            wordsAdded = updated.sumOf { it.trainedWords },
            bigramsAdded = updated.sumOf { it.bigramsAdded },
            trigramsAdded = updated.sumOf { it.trigramsAdded }
        )
    }

    private fun item(report: QualityReport, id: String): QualityItem =
        report.items.firstOrNull { it.id == id } ?: error("Missing quality item $id in ${report.items.map { it.id }}")

    private fun assertFails(report: QualityReport, id: String) {
        assertEquals("$id should FAIL", QualityStatus.FAIL, item(report, id).status)
        assertFalse("Report must not pass when $id fails", report.allPassed)
    }

    private fun assertNotRun(report: QualityReport, id: String) {
        assertEquals("$id should be NOT_RUN", QualityStatus.NOT_RUN, item(report, id).status)
        assertTrue("Report must count $id as not run", report.notRunCount >= 1)
        assertFalse("NOT_RUN must never allow a pass gate ($id)", report.allPassed)
    }

    @Test
    fun `clean output passes all nine checks and reports real new counts, seed-relative ranges and eval`() {
        val base = createBase()
        val report = QualityCheckEngine.run(
            base.request(systemSkipped = mapOf("2.txt" to 3, "3.txt" to 4))
        )
        assertTrue("Expected clean report to pass: ${report.items.map { it.id to it.status }}", report.allPassed)
        assertEquals(9, report.items.size)
        assertEquals(0, report.failedCount)
        assertEquals(0, report.notRunCount)

        val en = report.perLang.first { it.lang == "en" }
        assertEquals(2, en.newWords)
        assertEquals(1, en.newBigrams)
        assertEquals(1, en.newTrigrams)
        assertEquals(1, en.existingBigrams)
        assertEquals(1, en.existingTrigrams)
        assertEquals(10, en.bigramRangeMin)
        assertEquals(10, en.bigramRangeMax)
        assertEquals(7, en.trigramRangeMin)
        assertEquals(7, en.trigramRangeMax)
        assertEquals(3, en.evalSamples)
        assertEquals(200.0 / 3.0, en.evalAfterTop1, 0.0001)
        assertEquals(100.0, en.evalAfterTop3, 0.0001)
        assertEquals(200.0 / 3.0, en.evalBeforeTop3, 0.0001)

        val ar = report.perLang.first { it.lang == "ar" }
        assertEquals(2, ar.newWords)
        assertEquals(1, ar.newBigrams)
        assertEquals(1, ar.newTrigrams)
        assertEquals(12, ar.bigramRangeMin)
        assertEquals(12, ar.bigramRangeMax)
        assertEquals(6, ar.trigramRangeMin)
        assertEquals(6, ar.trigramRangeMax)

        val patcher = item(report, "patcher")
        assertEquals("patcher", patcher.id)
        assertTrue(patcher.summary.contains("14/14"))
        assertEquals(DictionaryPatcher.EXPECTED_HUNKS, patcher.count)

        val system = item(report, "system_messages")
        assertTrue(system.summary.contains("2.txt=3"))
        assertTrue(system.summary.contains("3.txt=4"))
        assertEquals(mapOf("2.txt" to 3, "3.txt" to 4), report.systemFiltered)

        val json = report.toJson().toString()
        val parsed = QualityReport.fromJson(json)
        assertNotNull(parsed)
        assertEquals(report.allPassed, parsed!!.allPassed)
        assertEquals(report.items, parsed.items)
        assertEquals(report.perLang, parsed.perLang)
        assertEquals(report.systemFiltered, parsed.systemFiltered)
    }

    @Test
    fun `html entity artifacts in output fail html_entities check`() {
        val base = createBase()
        File(base.dir, "trained_en.tsv").writeText("quot\t3\n&amp;quot;\t4\n", Charsets.UTF_8)
        val report = QualityCheckEngine.run(base.request())
        assertFails(report, "html_entities")
        val check = item(report, "html_entities")
        assertEquals(2, check.count)
        assertTrue(check.examples.any { it.contains("quot") })
        assertTrue("Examples must be capped at 10", check.examples.size <= 10)
    }

    @Test
    fun `trained system and service fragments fail system_messages and identify source files`() {
        val base = createBase()
        File(base.dir, "seed_en.tsv").appendText("changed\tname\t10\n", Charsets.UTF_8)
        File(base.dir, "seed_ar.tsv").appendText("تم\tحذف\tالرسالة\t6\n", Charsets.UTF_8)
        val en = base.result.perLang.first { it.lang == "en" }.copy(bigramsAdded = 2)
        val ar = base.result.perLang.first { it.lang == "ar" }.copy(trigramsAdded = 2)
        val polluted = base.result.copy(
            perLang = listOf(en, ar),
            bigramsAdded = 3,
            trigramsAdded = 3
        )
        val report = QualityCheckEngine.run(
            base.request(result = polluted, systemSkipped = mapOf("2.txt" to 7, "3.txt" to 2))
        )
        assertFails(report, "system_messages")
        val check = item(report, "system_messages")
        assertEquals(2, check.count)
        assertTrue(check.summary.contains("2.txt=7"))
        assertTrue(check.summary.contains("3.txt=2"))
        assertTrue(check.examples.any { it.contains("changed") })
        assertTrue(check.examples.any { it.contains("تم") || it.contains("حذف") })
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
        assertEquals(QualityStatus.PASS, item(report, "caps_and_ranges").status)
    }

    @Test
    fun `words in the wrong script fail wrong_script per language`() {
        val base = createBase()
        File(base.dir, "seed_en.tsv").writeText(
            File(base.dir, "seed_en.tsv").readText(Charsets.UTF_8)
                .replace("good\tmorning\t10", "مرحبا\tmorning\t10"),
            Charsets.UTF_8
        )
        File(base.dir, "seed_ar.tsv").writeText(
            File(base.dir, "seed_ar.tsv").readText(Charsets.UTF_8)
                .replace("مساء\tالخير\t12", "hello\tالخير\t12"),
            Charsets.UTF_8
        )
        val report = QualityCheckEngine.run(base.request())
        assertFails(report, "wrong_script")
        val check = item(report, "wrong_script")
        assertEquals(2, check.count)
        assertTrue(check.examples.any { it.contains("مرحبا") })
        assertTrue(check.examples.any { it.contains("hello") })
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
    }

    @Test
    fun `links emails phones digits and overlong words fail unsafe_tokens`() {
        val base = createBase()
        val unsafe = listOf(
            "https://evil.test/x\t3",
            "user@example.com\t3",
            "01012345678\t3",
            "abc123\t3",
            "a".repeat(TextProcessor.MAX_WORD_LEN + 1) + "\t3"
        )
        File(base.dir, "trained_en.tsv").writeText(
            "good\t3\nmorning\t4\n" + unsafe.joinToString("\n") + "\n",
            Charsets.UTF_8
        )
        val en = base.result.perLang.first { it.lang == "en" }.copy(trainedWords = 7)
        val polluted = base.result.withUpdated(en)
        val report = QualityCheckEngine.run(base.request(result = polluted))
        assertFails(report, "unsafe_tokens")
        val check = item(report, "unsafe_tokens")
        val joined = check.examples.joinToString("\n")
        assertTrue("Expected link example in: $joined", joined.contains("link"))
        assertTrue("Expected email example in: $joined", joined.contains("email"))
        assertTrue("Expected phone example in: $joined", joined.contains("phone"))
        assertTrue("Expected digits example in: $joined", joined.contains("digits"))
        assertTrue("Expected long word example in: $joined", joined.contains(">40 chars"))
        assertTrue(check.examples.size <= 10)
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
    }

    @Test
    fun `over-cap NEW words and NEW bigrams fail caps_and_ranges even though seed keeps original lines`() {
        val base = createBase()
        fun lettersOnly(i: Int): String {
            var n = i
            val sb = StringBuilder("word")
            do {
                sb.append(('a' + (n % 26)))
                n /= 26
            } while (n > 0)
            return sb.toString()
        }
        val overCapWords = (1..TrainingCaps.MAX_TRAINED_WORDS + 1).joinToString("\n") { "${lettersOnly(it)}\t3" } + "\n"
        File(base.dir, "trained_en.tsv").writeText(overCapWords, Charsets.UTF_8)

        val extraBigrams = buildString {
            repeat(TrainingCaps.MAX_BIGRAMS + 1) { append("good\tmorning\t10\n") }
        }
        File(base.dir, "seed_en.tsv").appendText(extraBigrams, Charsets.UTF_8)

        val en = base.result.perLang.first { it.lang == "en" }.copy(
            trainedWords = TrainingCaps.MAX_TRAINED_WORDS + 1,
            // 1 existing NEW bigram from base + MAX_BIGRAMS + 1 extra NEW lines
            bigramsAdded = TrainingCaps.MAX_BIGRAMS + 2
        )
        val polluted = base.result.withUpdated(en)
        val report = QualityCheckEngine.run(base.request(result = polluted))
        assertFails(report, "caps_and_ranges")
        val check = item(report, "caps_and_ranges")
        val joined = check.examples.joinToString("\n")
        assertTrue("Expected NEW word cap violation in: $joined", joined.contains("exceed NEW word cap"))
        assertTrue("Expected NEW bigram cap violation in: $joined", joined.contains("exceed cap"))
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
        assertEquals(QualityStatus.PASS, item(report, "existing_seed_unchanged").status)
        assertTrue(check.examples.size <= 10)
    }

    @Test
    fun `counts outside word range and seed-relative n-gram ranges fail caps_and_ranges`() {
        val base = createBase()
        File(base.dir, "seed_en.tsv").writeText(
            File(base.dir, "seed_en.tsv").readText(Charsets.UTF_8)
                .replace("good\tmorning\t10", "good\tmorning\t11")
                .replace("see\tyou\tsoon\t7", "see\tyou\tsoon\t8"),
            Charsets.UTF_8
        )
        File(base.dir, "seed_ar.tsv").writeText(
            File(base.dir, "seed_ar.tsv").readText(Charsets.UTF_8)
                .replace("مساء\tالخير\t12", "مساء\tالخير\t13"),
            Charsets.UTF_8
        )
        File(base.dir, "trained_en.tsv").writeText("good\t5\nmorning\t4\n", Charsets.UTF_8)
        File(base.dir, "trained_ar.tsv").writeText("مساء\t1\nجميل\t4\n", Charsets.UTF_8)
        val report = QualityCheckEngine.run(base.request())
        assertFails(report, "caps_and_ranges")
        val joined = item(report, "caps_and_ranges").examples.joinToString("\n")
        assertTrue("Expected word count range violation in: $joined", joined.contains("outside 2..4"))
        assertTrue("Expected bigram seed range violation in: $joined", joined.contains("outside 10..10"))
        assertTrue("Expected trigram seed range violation in: $joined", joined.contains("outside 7..7"))
        assertTrue("Expected Arabic bigram seed range violation in: $joined", joined.contains("outside 12..12"))
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
    }

    @Test
    fun `changed existing seed line fails existing_seed_unchanged`() {
        val base = createBase()
        File(base.dir, "seed_en.tsv").writeText(
            File(base.dir, "seed_en.tsv").readText(Charsets.UTF_8)
                .replace("hello\tworld\t10", "hello\tworld\t99"),
            Charsets.UTF_8
        )
        val report = QualityCheckEngine.run(base.request())
        assertFails(report, "existing_seed_unchanged")
        val check = item(report, "existing_seed_unchanged")
        assertEquals(1, check.count)
        assertTrue(check.examples.any { it.contains("expected") && it.contains("hello") })
        assertEquals(QualityStatus.PASS, item(report, "new_counts").status)
    }

    @Test
    fun `new_counts fails when reported counts differ from actual output files`() {
        val base = createBase()
        val en = base.result.perLang.first { it.lang == "en" }.copy(bigramsAdded = 99)
        val polluted = base.result.withUpdated(en)
        val report = QualityCheckEngine.run(base.request(result = polluted))
        assertFails(report, "new_counts")
        val check = item(report, "new_counts")
        val joined = check.examples.joinToString("\n")
        assertTrue("Expected actual NEW counts in: $joined", joined.contains("actual newWords=2, newBigrams=1, newTrigrams=1"))
        assertTrue("Expected mismatch detail in: $joined", joined.contains("bigrams=99"))
        assertEquals(QualityStatus.PASS, item(report, "caps_and_ranges").status)
    }

    @Test
    fun `holdout check not run is never a pass and blocks export gate`() {
        val base = createBase()
        val noHoldout = base.result.copy(
            totalEvalBefore = EnginePort.EvalResult(0, 0, 0),
            totalEvalAfter = EnginePort.EvalResult(0, 0, 0),
            totalHoldoutAvailable = 0
        )
        val report = QualityCheckEngine.run(base.request(result = noHoldout))
        assertNotRun(report, "holdout_eval")
        assertEquals(0, report.failedCount)
        try {
            ExportManager.writeExportZip(ByteArrayOutputStream(), base.dir, base.dict, qualityReport = report)
            org.junit.Assert.fail("Expected not_run report to block export")
        } catch (e: ExportManager.QualityGateException) {
            assertNotNull(e.qualityReport)
            assertTrue(e.message!!.contains("not run"))
        }
    }

    @Test
    fun `missing Dictionary_kt marks patcher not run instead of pass and blocks gate`() {
        val base = createBase()
        val report = QualityCheckEngine.run(base.request(dict = null))
        assertNotRun(report, "patcher")
        assertFalse(report.allPassed)
    }

    @Test
    fun `unsupported Dictionary_kt fails patcher check and allPassed`() {
        val base = createBase()
        val bad = File(tmp.root, "BadDictionary_for_quality.kt").apply {
            writeText("class Dictionary { fun unrelated() = Unit }", Charsets.UTF_8)
        }
        val report = QualityCheckEngine.run(base.request(dict = bad))
        assertFails(report, "patcher")
        val check = item(report, "patcher")
        assertTrue(check.summary.contains("unsupported") || check.summary.contains("hunks"))
        assertTrue(check.examples.any { it.contains("0 of 14") })
    }

    @Test
    fun `already patched Dictionary_kt passes patcher check only when all required snippets are present`() {
        val base = createBase()
        val alreadyPatched = File(tmp.root, "AlreadyPatched_for_quality.kt").apply {
            writeText(
                com.example.engine.export.DictionaryPatcher.patch(loadFixtureText()).patchedSource,
                Charsets.UTF_8
            )
        }
        val report = QualityCheckEngine.run(base.request(dict = alreadyPatched))
        assertTrue(report.allPassed)
        val check = item(report, "patcher")
        assertEquals(QualityStatus.PASS, check.status)
        assertTrue(check.summary.contains("already patched"))
        assertEquals(com.example.engine.export.DictionaryPatcher.EXPECTED_HUNKS, check.count)
    }

    @Test
    fun `real training output passes automatic quality check and exports without override`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'habitz', 50)")
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'rareword', 2)")
            sqLite.execSQL("INSERT INTO bigram_counts(lang, prev, next, count) VALUES('en', 'good', 'morning', 12)")
            sqLite.execSQL("INSERT INTO trigram_counts(lang, prev2, prev, next, count) VALUES('en', 'see', 'you', 'soon', 9)")
            sqLite.execSQL("INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES('en', NULL, 'good', 'morning')")
            sqLite.execSQL("INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES('en', 'see', 'you', 'soon')")

            val lexDir = tmp.newFolder("lex_quality")
            File(lexDir, "lex_en.bin").writeBytes(LexBuilder("en").apply {
                word("good", 100, 0)
                word("morning", 100, 0)
            }.build())
            val activeDir = tmp.newFolder("active_quality")
            val backups = BackupManager(tmp.newFolder("backups_quality"), activeDir)
            val engine = TrainingEngine(db, lexDir, emptyMap(), activeDir, backups)
            val result = engine.run(dryRun = false)
            assertFalse(result.cancelled)
            assertTrue(result.wordsAdded > 0)

            val dict = File(tmp.root, "Dictionary_integration.kt").apply { writeText(loadFixtureText(), Charsets.UTF_8) }
            val report = QualityCheckEngine.run(
                QualityCheckEngine.Request(
                    trainedDir = activeDir,
                    langs = listOf("en"),
                    originalSeedLines = result.originalSeedLines,
                    trainingResult = result,
                    systemSkippedByFile = mapOf("2.txt" to 1),
                    dictionaryFile = dict,
                    generatedAt = result.dateLabel
                )
            )
            assertTrue("Expected real training report to pass: ${report.items.map { it.id to it.status }}", report.allPassed)
            val en = report.perLang.single()
            assertEquals(result.perLang.single().trainedWords, en.newWords)
            assertEquals(result.bigramsAdded, en.newBigrams)
            assertEquals(result.trigramsAdded, en.newTrigrams)
            assertTrue(en.evalSamples > 0)

            val bos = ByteArrayOutputStream()
            val summary = ExportManager.writeExportZip(bos, activeDir, dict, qualityReport = report)
            assertTrue(summary.hasPatchedDictionary)
            assertTrue("manifest.json" in summary.entryNames)
        } finally {
            db.close()
        }
    }

}
