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
}
