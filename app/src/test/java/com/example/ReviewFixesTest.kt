package com.example

import android.content.Context
import android.content.pm.ApplicationInfo
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.lens.ProjectInspector
import com.example.engine.processing.ChatParser
import com.example.engine.processing.ChatParserRegistry
import com.example.engine.processing.ChatProcessorEngine
import com.example.engine.processing.EncodingDetector
import com.example.engine.processing.TelegramJsonParser
import com.example.engine.processing.TextProcessor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ReviewFixesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `P1 failed lexicon build does not replace previous valid engine and own rows appear when missing`() {
        val inspector = ProjectInspector(
            projectDir = tmp.newFolder("p1_proj"),
            overridesDir = tmp.newFolder("p1_ovr"),
            lexOutDir = tmp.newFolder("p1_lex"),
            workDir = tmp.newFolder("p1_work")
        )
        val goodZip = buildZip(
            "Glass/Dictionary.kt" to "class Dictionary".toByteArray(),
            "Glass/tools/lexicon/data/dict_en.tsv" to "hello\t200\tA\nworld\t150\tA\n".toByteArray()
        )
        val first = inspector.importProjectZip(ByteArrayInputStream(goodZip), "good.zip")
        assertEquals(2, first.builtLexicons.single().wordCount)

        // Missing own_en.txt and own_ar.txt MUST still appear so users can add them manually
        val ownEn = first.files.first { it.name == "own_en.txt" }
        val ownAr = first.files.first { it.name == "own_ar.txt" }
        assertFalse(ownEn.found)
        assertEquals("missing_optional", ownEn.statusCode)
        assertFalse(ownAr.found)
        assertEquals("missing_optional", ownAr.statusCode)

        // Corrupt archive: valid English + Arabic with >255 distinct Unicode chars triggers build failure
        val tooManyChars = (0x0100..0x0220).map { it.toChar() }.joinToString("")
        val badZip = buildZip(
            "Glass/Dictionary.kt" to "class Dictionary".toByteArray(),
            "Glass/tools/lexicon/data/dict_en.tsv" to "other\t100\tA\n".toByteArray(),
            "Glass/tools/lexicon/data/dict_ar.tsv" to "$tooManyChars\t100\tA\n".toByteArray()
        )
        try {
            inspector.importProjectZip(ByteArrayInputStream(badZip), "bad.zip")
            fail("Expected InvalidEngineException on failed lexicon build")
        } catch (e: ProjectInspector.InvalidEngineException) {
            assertEquals("lex_build_failed", e.errorCode)
        }

        // Previous good engine MUST remain completely intact
        val preserved = inspector.inspect("good.zip")
        assertEquals(1, preserved.builtLexicons.size)
        assertEquals(2, preserved.builtLexicons.single().wordCount)
    }

    @Test
    fun `P2 parse error rolls back checkpoint to last committed batch so no messages are lost on resume`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val chatFile = File(tmp.root, "flaky.crash")
            chatFile.writeText((1..50).joinToString("\n") { "alpha beta gamma delta line" })

            var shouldFail = true
            val flakyParser = object : ChatParser {
                override val id = "flaky_crash"
                override fun canParse(fileName: String, sampleLines: List<String>) = fileName.endsWith(".crash")
                override fun parse(
                    file: File,
                    charset: Charset,
                    skipLines: Long,
                    isCancelled: () -> Boolean,
                    onMessage: (String, Long) -> Unit
                ) {
                    val lines = file.readLines(charset)
                    for ((idx, line) in lines.withIndex()) {
                        val ln = (idx + 1).toLong()
                        if (ln <= skipLines) continue
                        if (shouldFail && ln == 25L) throw IllegalStateException("Injected parse crash")
                        onMessage(line, ln)
                    }
                }
            }
            ChatParserRegistry.register(flakyParser)

            db.dao().insertFile(
                com.example.data.ImportedFileEntity(
                    fileName = chatFile.name,
                    storedPath = chatFile.absolutePath,
                    sizeBytes = chatFile.length(),
                    format = "flaky_crash",
                    encoding = "UTF-8",
                    status = "pending"
                )
            )
            val engine = ChatProcessorEngine(db)
            engine.processAll(TextProcessor.Options(removeDuplicates = false))

            val afterError = db.dao().getAllFiles().single()
            assertEquals("error", afterError.status)
            assertEquals("Checkpoint MUST stay at last committed batch (0)", 0L, afterError.processedLines)
            assertEquals(0, afterError.messageCount)

            // Resume after error is resolved — ALL 50 messages must be processed cleanly
            shouldFail = false
            val stats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
            assertEquals(1, stats.filesProcessed)
            assertEquals(50, stats.messages)
        } finally {
            db.close()
        }
    }

    @Test
    fun `P5 manifest disables Android cloud backup`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val flags = ctx.applicationInfo.flags
        assertEquals(0, flags and ApplicationInfo.FLAG_ALLOW_BACKUP)
    }

    @Test
    fun `P6 sampleEligibleWords orders strictly by count descending then word ascending`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val sqLite = db.openHelper.writableDatabase
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'zeta', 10)")
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'alpha', 50)")
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'beta', 50)")
            sqLite.execSQL("INSERT INTO word_counts(lang, word, count) VALUES('en', 'rare', 2)")
            val top = db.dao().sampleEligibleWords("en", minCount = 5, limit = 10)
            assertEquals(listOf("alpha", "beta", "zeta"), top)
        } finally {
            db.close()
        }
    }

    @Test
    fun `P7 strips UTF-16LE BOM for Telegram JSON and detects short Windows-1256 Arabic`() {
        val json = """{"name":"G","messages":[{"id":1,"type":"message","text":"Hello BOM"}]}"""
        val bomBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + json.toByteArray(Charsets.UTF_16LE)
        val f = File(tmp.root, "bom_telegram.json").apply { writeBytes(bomBytes) }

        val cs = EncodingDetector.detect(f)
        assertEquals(Charsets.UTF_16LE, cs)
        val out = ArrayList<String>()
        TelegramJsonParser().parse(f, cs, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("Hello BOM"), out)

        val win1256 = Charset.forName("windows-1256")
        val shortAr = "مر".toByteArray(win1256)
        assertEquals(win1256, EncodingDetector.detect(shortAr))
    }

    @Test
    fun `holdout stores multiple bigrams and trigrams from held-out messages`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            // Find a message that deterministically lands in the 5% holdout bucket
            val holdoutMsg = (0 until 500)
                .map { "alpha beta gamma delta epsilon zeta $it" }
                .first { TextProcessor.process(it, TextProcessor.Options())!!.isHoldout }
            val f = File(tmp.root, "holdout.txt").apply { writeText(holdoutMsg) }
            db.dao().insertFile(
                com.example.data.ImportedFileEntity(
                    fileName = f.name,
                    storedPath = f.absolutePath,
                    sizeBytes = f.length(),
                    format = "plain_txt",
                    encoding = "UTF-8",
                    status = "pending"
                )
            )
            ChatProcessorEngine(db).processAll(TextProcessor.Options(removeDuplicates = false))
            // 6 valid words -> 6 bigrams + 4 trigrams = 10 holdout rows (previously only 2!)
            assertTrue("Expected > 2 holdout rows, got ${db.dao().countHoldout()}", db.dao().countHoldout() >= 6)
        } finally {
            db.close()
        }
    }

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }
}
