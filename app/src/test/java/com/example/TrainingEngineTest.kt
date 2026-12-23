package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.lens.LexBuilder
import com.example.engine.train.BackupManager
import com.example.engine.train.TrainingCaps
import com.example.engine.train.TrainingEngine
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class TrainingEngineTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `dry run writes zero files or backups and logs dry history, real run preserves seed verbatim and measures eval`() = runBlocking {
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

            val lexDir = tmp.newFolder("lex")
            File(lexDir, "lex_en.bin").writeBytes(LexBuilder("en").apply {
                word("good", 100, 0)
                word("morning", 100, 0)
            }.build())

            val origSeed = File(tmp.root, "seed_en.tsv").apply {
                writeText("hello\tworld\t11\n")
            }
            val activeDir = tmp.newFolder("active")
            val backupsDir = tmp.newFolder("backups")
            val backups = BackupManager(backupsDir, activeDir)
            val engine = TrainingEngine(db, lexDir, mapOf("en" to origSeed), activeDir, backups)

            // 1. Dry run MUST NOT write any files or backups
            val dry = engine.run(dryRun = true)
            assertTrue(dry.dryRun)
            assertNull(dry.backupId)
            assertEquals(1, dry.wordsAdded)
            assertEquals(1, dry.bigramsAdded)
            assertEquals(1, dry.trigramsAdded)
            assertEquals(0, dry.totalEvalBefore.top3Hits)
            assertEquals(2, dry.totalEvalAfter.top3Hits)
            assertTrue(activeDir.listFiles().isNullOrEmpty())
            assertNull(backups.latestManifest())
            assertEquals("dry", db.dao().getHistory().single().mode)

            // 2. Real run writes trained_en.tsv (scaled 2..4) and seed_en.tsv (preserving original line verbatim)
            val real = engine.run(dryRun = false)
            assertNotNull(real.backupId)
            val trainedFile = File(activeDir, "trained_en.tsv")
            val seedFile = File(activeDir, "seed_en.tsv")
            assertTrue(trainedFile.isFile)
            assertTrue(seedFile.isFile)

            val trainedLines = trainedFile.readLines().filter { it.isNotBlank() }
            assertEquals(1, trainedLines.size)
            val scaledWord = trainedLines[0].split('\t')[1].toInt()
            assertTrue(scaledWord in TrainingCaps.TRAINED_WORD_MIN_SCALED..TrainingCaps.TRAINED_WORD_MAX_SCALED)

            val seedLines = seedFile.readLines().filter { it.isNotBlank() }
            assertEquals("Original seed line and count must be preserved verbatim", "hello\tworld\t11", seedLines[0])
            assertTrue(seedLines.any { it.startsWith("good\tmorning\t") })
            assertTrue(seedLines.any { it.startsWith("see\tyou\tsoon\t") })
            assertEquals(2, db.dao().getHistory().size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `R7 total per-language caps subtract existing seed lines and skip normalized duplicates`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.beginTransaction()
            try {
                // Insert one bigram matching an existing seed line with different casing (should dedup)
                sqLite.execSQL("INSERT INTO bigram_counts(lang, prev, next, count) VALUES('en', 'hello', 'world', 50)")
                // Insert 20 new distinct bigrams (budget left will be 5 when seed has MAX_BIGRAMS - 5)
                for (i in 1..20) {
                    sqLite.execSQL("INSERT INTO bigram_counts(lang, prev, next, count) VALUES('en', 'p$i', 'n$i', ${40 - i})")
                }
                sqLite.setTransactionSuccessful()
            } finally {
                sqLite.endTransaction()
            }

            val seedLines = buildString {
                append("Hello\tWorld\t9\n") // normalizes to hello/world
                for (i in 1 until TrainingCaps.MAX_BIGRAMS - 5) {
                    append("orig$i\tword$i\t5\n")
                }
            }
            val origSeed = File(tmp.root, "seed_en_r7.tsv").apply { writeText(seedLines) }
            val existingCount = TrainingCaps.MAX_BIGRAMS - 5
            val lexDir = tmp.newFolder("lex_r7")
            val activeDir = tmp.newFolder("active_r7")
            val backups = BackupManager(tmp.newFolder("backups_r7"), activeDir)
            val engine = TrainingEngine(db, lexDir, mapOf("en" to origSeed), activeDir, backups)

            val res = engine.run(dryRun = false)
            assertEquals("Only remaining cap budget (5) should be added", 5, res.bigramsAdded)

            val outLines = File(activeDir, "seed_en.tsv").readLines().filter { it.isNotBlank() }
            assertEquals(TrainingCaps.MAX_BIGRAMS, outLines.size)
            assertEquals("Original Hello/World line preserved verbatim", "Hello\tWorld\t9", outLines[0])
            assertTrue("Normalized duplicate 'hello\tworld' must NOT be appended", outLines.none { it.startsWith("hello\tworld\t") })
            assertEquals(existingCount + 5, outLines.size)
        } finally {
            db.close()
        }
    }

    @Test
    fun `R8 backup restore preserves untouched Arabic files after English-only training`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'newword', 10)")

            val activeDir = tmp.newFolder("active_r8")
            File(activeDir, "trained_ar.tsv").writeText("كلمة\t3\n")
            File(activeDir, "seed_ar.tsv").writeText("صباح\tالخير\t8\n")
            File(activeDir, "trained_en.tsv").writeText("oldword\t2\n")

            val backups = BackupManager(tmp.newFolder("backups_r8"), activeDir)
            val engine = TrainingEngine(db, tmp.newFolder("lex_r8"), emptyMap(), activeDir, backups)

            engine.run(dryRun = false)
            assertTrue(File(activeDir, "trained_en.tsv").readText().contains("newword"))
            assertTrue(File(activeDir, "trained_ar.tsv").isFile)

            // Restore MUST bring back oldword AND keep Arabic files completely intact
            backups.restoreLatest()
            assertEquals("oldword\t2\n", File(activeDir, "trained_en.tsv").readText())
            assertEquals("كلمة\t3\n", File(activeDir, "trained_ar.tsv").readText())
            assertEquals("صباح\tالخير\t8\n", File(activeDir, "seed_ar.tsv").readText())
        } finally {
            db.close()
        }
    }

    @Test
    fun `R3 loadFairHoldoutForLang samples English fairly and keeps Arabic intact beyond 5000 rows`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.beginTransaction()
            try {
                for (i in 1..6_000) {
                    sqLite.execSQL("INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES('en', NULL, 'w$i', 't$i')")
                }
                for (i in 1..50) {
                    sqLite.execSQL("INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES('ar', NULL, 'ك$i', 'ت$i')")
                }
                sqLite.setTransactionSuccessful()
            } finally {
                sqLite.endTransaction()
            }

            val (enRows, enTotal) = TrainingEngine.loadFairHoldoutForLang(db.dao(), "en", limit = 5_000)
            val (arRows, arTotal) = TrainingEngine.loadFairHoldoutForLang(db.dao(), "ar", limit = 5_000)
            assertEquals(6_000, enTotal)
            assertTrue("Expected strided sample <= 5000 and > 0, got ${enRows.size}", enRows.size in 1..5_000)
            assertEquals(50, arTotal)
            assertEquals(50, arRows.size)
            assertTrue(arRows.all { it.lang == "ar" })
        } finally {
            db.close()
        }
    }

    @Test
    fun `R4 loadFromDirWithFallback preserves original seed for untrained language`() {
        val activeDir = tmp.newFolder("active_r4").apply {
            File(this, "trained_ar.tsv").writeText("كلمة\t3\n")
        }
        val origSeedFile = File(tmp.root, "orig_seed_en.tsv").apply {
            writeText("good\tmorning\t7\nsee\tyou\tsoon\t9\n")
        }
        val fallbackSeed = com.example.engine.port.TrainedLexiconStore.loadSeedTsv("en", origSeedFile)
        val loaded = com.example.engine.port.TrainedLexiconStore.loadFromDirWithFallback("en", activeDir, fallbackSeed)

        assertEquals(0, loaded.wordCount)
        assertEquals(7, loaded.seedBigrams["good"]?.get("morning"))
        assertEquals(9, loaded.seedTrigrams["see you"]?.get("soon"))
    }

    @Test
    fun `R1 cancelling during staged write leaves previous live activeOutDir untouched`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'newword', 20)")

            val activeDir = tmp.newFolder("active_r1")
            File(activeDir, "trained_en.tsv").writeText("previous\t3\n")
            File(activeDir, "seed_en.tsv").writeText("keep\tme\t5\n")

            val backups = BackupManager(tmp.newFolder("backups_r1"), activeDir)
            val engine = TrainingEngine(db, tmp.newFolder("lex_r1"), emptyMap(), activeDir, backups)

            var cancelFlag = false
            val res = engine.run(
                dryRun = false,
                isCancelled = { cancelFlag },
                onProgress = { _, detail ->
                    if (detail == "writing") cancelFlag = true
                }
            )
            assertTrue("Expected cancelled training result", res.cancelled)
            assertEquals("previous\t3\n", File(activeDir, "trained_en.tsv").readText())
            assertEquals("keep\tme\t5\n", File(activeDir, "seed_en.tsv").readText())
        } finally {
            db.close()
        }
    }
}
