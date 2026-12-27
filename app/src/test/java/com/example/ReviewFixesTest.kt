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
import com.example.engine.processing.GenericJsonParser
import com.example.engine.processing.ProcessingService
import com.example.engine.processing.TelegramJsonParser
import com.example.engine.processing.TextProcessor
import com.example.engine.processing.WhatsAppTxtParser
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
            chatFile.writeText((1..50).joinToString("\n") { "alpha beta gamma delta line $it" })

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

    @Test
    fun `R3 WhatsApp 2050-message cancel and resume at batch boundary drops zero messages`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val chatFile = File(tmp.root, "wa_boundary.txt")
            val content = buildString {
                for (i in 1..2050) {
                    append("12/20/26, 4:15 PM - Ali: unique message number $i hello world\n")
                    if (i % 500 == 0) append("continuation line $i\n")
                }
            }
            chatFile.writeText(content)

            // Direct parser cursor check: emitted cursor MUST be the previous message's last line, NOT the next header
            val emitted = ArrayList<Pair<String, Long>>()
            WhatsAppTxtParser().parse(chatFile, Charsets.UTF_8, 0L, { false }) { msg, cursor ->
                emitted += msg to cursor
            }
            assertEquals(2050, emitted.size)
            assertEquals(1L, emitted[0].second)
            assertEquals(2L, emitted[1].second)

            db.dao().insertFile(
                com.example.data.ImportedFileEntity(
                    fileName = chatFile.name,
                    storedPath = chatFile.absolutePath,
                    sizeBytes = chatFile.length(),
                    format = "whatsapp_txt",
                    encoding = "UTF-8",
                    status = "pending"
                )
            )

            // Cancel after first 2,000-message flush commits, then resume to EOF
            val engine = ChatProcessorEngine(db)
            var cancelled = false
            engine.processAll(
                options = TextProcessor.Options(removeDuplicates = false),
                isCancelled = { cancelled },
                onProgress = { _, _, msgs ->
                    if (msgs >= 2000) cancelled = true
                }
            )
            val mid = db.dao().getAllFiles().single()
            assertEquals("pending", mid.status)
            assertEquals(2000, mid.messageCount)
            assertEquals("Cursor must stop at message 2000's last line (including its continuation)", 2004L, mid.processedLines)

            val finalStats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
            assertEquals(1, finalStats.filesProcessed)
            assertEquals(2050, finalStats.messages)
        } finally {
            db.close()
        }
    }

    @Test
    fun `P2 post-flush parse error preserves committed batch and resumes cleanly`() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        try {
            val chatFile = File(tmp.root, "postflush.crash2")
            chatFile.writeText((1..2050).joinToString("\n") { "alpha beta gamma delta msg $it" })

            var shouldFail = true
            val parser = object : ChatParser {
                override val id = "postflush_crash"
                override fun canParse(fileName: String, sampleLines: List<String>) = fileName.endsWith(".crash2")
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
                        if (shouldFail && ln == 2020L) throw IllegalStateException("Injected post-flush crash")
                        onMessage(line, ln)
                    }
                }
            }
            ChatParserRegistry.register(parser)

            db.dao().insertFile(
                com.example.data.ImportedFileEntity(
                    fileName = chatFile.name,
                    storedPath = chatFile.absolutePath,
                    sizeBytes = chatFile.length(),
                    format = "postflush_crash",
                    encoding = "UTF-8",
                    status = "pending"
                )
            )
            val engine = ChatProcessorEngine(db)
            engine.processAll(TextProcessor.Options(removeDuplicates = false))

            val afterError = db.dao().getAllFiles().single()
            assertEquals("error", afterError.status)
            assertEquals(2000L, afterError.processedLines)
            assertEquals(2000, afterError.messageCount)

            shouldFail = false
            val stats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
            assertEquals(1, stats.filesProcessed)
            assertEquals(2050, stats.messages)
        } finally {
            db.close()
        }
    }

    @Test
    fun `R4 failed addMissingFileAndRebuild leaves live overrides and lexicons untouched`() {
        val overridesDir = tmp.newFolder("r4_ovr")
        val inspector = ProjectInspector(
            projectDir = tmp.newFolder("r4_proj"),
            overridesDir = overridesDir,
            lexOutDir = tmp.newFolder("r4_lex"),
            workDir = tmp.newFolder("r4_work")
        )
        val goodZip = buildZip(
            "Glass/Dictionary.kt" to "class Dictionary".toByteArray(),
            "Glass/tools/lexicon/data/dict_en.tsv" to "hello\t200\tA\nworld\t150\tA\n".toByteArray()
        )
        inspector.importProjectZip(ByteArrayInputStream(goodZip), "good.zip")

        // Seed a known good live override file
        inspector.addMissingFile("own_en.txt", ByteArrayInputStream("customword\n".toByteArray()))
        val badAr = (0x0100..0x0220).map { it.toChar() }.joinToString("") + "\t100\tA\n"
        try {
            inspector.addMissingFileAndRebuild(
                exactName = "dict_ar.tsv",
                input = ByteArrayInputStream(badAr.toByteArray()),
                projectName = "good.zip",
                preferredEdition = "v2"
            )
            fail("Expected InvalidEngineException on bad override")
        } catch (e: ProjectInspector.InvalidEngineException) {
            assertEquals("lex_build_failed", e.errorCode)
        }

        // Bad dict_ar.tsv MUST NOT be persisted in live overridesDir
        assertFalse(File(overridesDir, "dict_ar.tsv").exists())
        assertTrue(File(overridesDir, "own_en.txt").exists())

        // Previous good English lexicon MUST still be intact and rebuildable cleanly
        val after = inspector.switchEdition("good.zip", "v2")
        assertEquals(1, after.builtLexicons.size)
        assertEquals(3, after.builtLexicons.single().wordCount) // hello, world, customword
    }

    @Test
    fun `R5 ProcessingService marks busy synchronously on start`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ProcessingService.start(ctx, resetFirst = false)
        assertTrue("ProcessingService.isBusy() must be true immediately after start()", ProcessingService.isBusy())
        ProcessingService.cancel()
        val intent = android.content.Intent(ctx, ProcessingService::class.java).apply {
            action = ProcessingService.ACTION_START
            putExtra(ProcessingService.EXTRA_RESET, false)
        }
        val controller = org.robolectric.Robolectric.buildService(ProcessingService::class.java, intent)
            .create()
            .startCommand(0, 1)
        val deadline = System.currentTimeMillis() + 3_000L
        while (ProcessingService.isBusy() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        assertFalse(ProcessingService.isBusy())
        controller.destroy()
    }

    @Test
    fun `R5 cancel between start and onStartCommand is preserved`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        ProcessingService.start(ctx, resetFirst = false)
        ProcessingService.cancel()
        val intent = android.content.Intent(ctx, ProcessingService::class.java).apply {
            action = ProcessingService.ACTION_START
            putExtra(ProcessingService.EXTRA_RESET, false)
        }
        val controller = org.robolectric.Robolectric.buildService(ProcessingService::class.java, intent)
            .create()
            .startCommand(0, 1)
        val deadline = System.currentTimeMillis() + 3_000L
        while (ProcessingService.isBusy() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
        }
        assertFalse("Service should finish immediately without running work", ProcessingService.status.value.active)
        assertEquals("cancelled", ProcessingService.status.value.stage)
        assertTrue(ProcessingService.status.value.cancelled)
        controller.destroy()
    }

    @Test
    fun `R5 cancel after starting job B while job A is active is preserved`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        // Start Job A and let its onStartCommand run
        ProcessingService.start(ctx, resetFirst = false)
        val intentA = android.content.Intent(ctx, ProcessingService::class.java).apply {
            action = ProcessingService.ACTION_START
            putExtra(ProcessingService.EXTRA_RESET, false)
        }
        val controller = org.robolectric.Robolectric.buildService(ProcessingService::class.java, intentA)
            .create()
            .startCommand(0, 1)

        // Start Job B (superseding A), then immediately Cancel BEFORE B's onStartCommand executes
        ProcessingService.start(ctx, resetFirst = true)
        ProcessingService.cancel()

        val intentB = android.content.Intent(ctx, ProcessingService::class.java).apply {
            action = ProcessingService.ACTION_START
            putExtra(ProcessingService.EXTRA_RESET, true)
        }
        controller.get().onStartCommand(intentB, 0, 2)

        val deadline = System.currentTimeMillis() + 3_000L
        while (ProcessingService.isBusy() && System.currentTimeMillis() < deadline) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
            Thread.sleep(20)
        }
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse("Service should finish without running Job B", ProcessingService.status.value.active)
        assertEquals("cancelled", ProcessingService.status.value.stage)
        assertTrue(ProcessingService.status.value.cancelled)
        controller.destroy()
    }

    @Test
    fun `R7 strips BOM for UTF-16BE generic JSON and UTF-8 BOM JSONL`() {
        val json = """[{"text":"First BE"},{"text":"Second BE"}]"""
        val beBytes = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + json.toByteArray(Charsets.UTF_16BE)
        val beFile = File(tmp.root, "be_generic.json").apply { writeBytes(beBytes) }
        val beCs = EncodingDetector.detect(beFile)
        assertEquals(Charsets.UTF_16BE, beCs)
        val beOut = ArrayList<String>()
        GenericJsonParser().parse(beFile, beCs, 0L, { false }) { msg, _ -> beOut += msg }
        assertEquals(listOf("First BE", "Second BE"), beOut)

        val jsonl = "\uFEFF{\"text\":\"First JSONL\"}\n{\"text\":\"Second JSONL\"}\n"
        val jsonlFile = File(tmp.root, "bom.json").apply { writeText(jsonl, Charsets.UTF_8) }
        val jsonlCs = EncodingDetector.detect(jsonlFile)
        val jsonlOut = ArrayList<String>()
        GenericJsonParser().parse(jsonlFile, jsonlCs, 0L, { false }) { msg, _ -> jsonlOut += msg }
        assertEquals(listOf("First JSONL", "Second JSONL"), jsonlOut)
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
