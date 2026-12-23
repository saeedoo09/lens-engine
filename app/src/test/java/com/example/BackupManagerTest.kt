package com.example

import com.example.engine.train.BackupManager
import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BackupManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `backup restores verified files and refuses corrupted snapshot without wiping live dir`() {
        val activeDir = tmp.newFolder("active")
        val backupsDir = tmp.newFolder("backups")
        File(activeDir, "trained_en.tsv").writeText("original\t3\n")
        File(activeDir, "seed_en.tsv").writeText("hi\tthere\t7\n")

        val mgr = BackupManager(backupsDir, activeDir)
        val snap = mgr.createBackup(listOf("trained_en.tsv", "seed_en.tsv"), "test")
        assertEquals(2, snap.files.size)

        // Mutate live files and restore
        File(activeDir, "trained_en.tsv").writeText("modified\t4\n")
        mgr.restoreLatest()
        assertEquals("original\t3\n", File(activeDir, "trained_en.tsv").readText())

        // Corrupt backed-up file — restore MUST throw and preserve live dir
        File(File(backupsDir, snap.id), "trained_en.tsv").writeText("corrupted\t1\n")
        File(activeDir, "trained_en.tsv").writeText("safe_live\t3\n")
        try {
            mgr.restoreLatest()
            fail("Expected IOException on checksum mismatch")
        } catch (_: IOException) {
            // expected
        }
        assertEquals("safe_live\t3\n", File(activeDir, "trained_en.tsv").readText())
    }
}
