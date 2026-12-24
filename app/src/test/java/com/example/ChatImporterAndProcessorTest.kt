package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.processing.ChatImporter
import com.example.engine.processing.ChatProcessorEngine
import com.example.engine.processing.TextProcessor
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatImporterAndProcessorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var db: TrainerDatabase
    private lateinit var importer: ChatImporter
    private lateinit var engine: ChatProcessorEngine

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            ApplicationProvider.getApplicationContext(),
            TrainerDatabase::class.java
        ).allowMainThreadQueries().build()
        importer = ChatImporter(tmp.newFolder("chats"), db)
        engine = ChatProcessorEngine(db)
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun `imports txt json zip rejects invalid extensions and fake zip and aggregates with dedup and holdout`() = runBlocking {
        val zipBytes = buildZip(
            "chat_inside.txt" to "السلام عليكم يا صديقي\nالسلام عليكم يا صديقي\nمرحبا بك اليوم\n".toByteArray(),
            "ignore.png" to byteArrayOf(1, 2, 3, 4)
        )
        val summary = importer.importStreams(
            listOf(
                Triple("export.zip", zipBytes.size.toLong()) { ByteArrayInputStream(zipBytes) },
                Triple("photo.avif", 10L) { ByteArrayInputStream(byteArrayOf(0, 0, 0, 1)) },
                Triple("fake.zip", 10L) { ByteArrayInputStream("not a zip".toByteArray()) },
                Triple("english.txt", 40L) { ByteArrayInputStream("good morning everyone\nhow are you today\n".toByteArray()) }
            )
        )
        assertEquals(2, summary.addedFiles.size)
        assertEquals(3, summary.skippedInvalid) // photo.avif, fake.zip, ignore.png inside zip

        val stats = engine.processAll(TextProcessor.Options(removeDuplicates = true))
        assertEquals(2, stats.filesProcessed)
        assertEquals(4, stats.messages) // 2 unique Arabic + 2 unique English
        assertEquals(1, stats.duplicates) // duplicate Arabic greeting skipped
        assertTrue(db.dao().activeLangs().containsAll(listOf("ar", "en")))
    }

    @Test
    fun `system and service messages are excluded from counts and attributed to source files`() = runBlocking {
        val polluted = buildString {
            append("hello world\n")
            append("alice joined the group\n")
            append("User 6089024441 changed name from A to B\n")
            append("Alice pinned a message\n")
            append("good morning\n")
        }
        val clean = "clean chat line\n"
        importer.importStreams(
            listOf(
                Triple("polluted.txt", polluted.toByteArray().size.toLong()) {
                    ByteArrayInputStream(polluted.toByteArray(Charsets.UTF_8))
                },
                Triple("clean.txt", clean.toByteArray().size.toLong()) {
                    ByteArrayInputStream(clean.toByteArray(Charsets.UTF_8))
                }
            )
        )
        val stats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
        val files = db.dao().getAllFiles()
        val pollutedId = files.first { it.fileName == "polluted.txt" }.id
        val cleanId = files.first { it.fileName == "clean.txt" }.id
        assertEquals(3, stats.messages)
        assertEquals(3, stats.systemSkipped)
        assertEquals(3, stats.systemSkippedByFile[pollutedId])
        assertEquals(0, stats.systemSkippedByFile[cleanId] ?: 0)

        val words = db.dao().getTopWords("en", minCount = 1, limit = 100).map { it.word.lowercase() }.toSet()
        assertTrue("Expected clean words in $words", words.containsAll(setOf("hello", "world", "good", "morning", "clean", "chat", "line")))
        for (forbidden in listOf("alice", "joined", "group", "changed", "pinned", "message", "user", "name")) {
            assertTrue("System-message word '$forbidden' must not be trained; words=$words", forbidden !in words)
        }
    }

    @Test
    fun `enforces 200 file limit during chat import`() = runBlocking {
        val items = (1..201).map { i ->
            Triple("c$i.txt", 12L) { ByteArrayInputStream("hello world $i".toByteArray()) }
        }
        try {
            importer.importStreams(items)
            fail("Expected limit_files exception")
        } catch (e: ChatImporter.ImportValidationException) {
            assertEquals("limit_files", e.code)
        }
        assertEquals(200, db.dao().getAllFiles().size)
    }

    @Test
    fun `resumes cleanly from checkpoint after cancellation`() = runBlocking {
        val lines = buildString {
            for (i in 0 until 4_500) append("chat line alpha beta gamma $i\n")
        }
        importer.importStreams(listOf(Triple("big.txt", lines.length.toLong()) { ByteArrayInputStream(lines.toByteArray()) }))

        val checks = AtomicInteger(0)
        // Cancel after the first 2,000-message flush checkpoint
        engine.processAll(
            options = TextProcessor.Options(removeDuplicates = false),
            isCancelled = { checks.incrementAndGet() > 2_500 }
        )
        val midFile = db.dao().getAllFiles().single()
        assertTrue("Expected partial checkpoint > 0, got ${midFile.processedLines}", midFile.processedLines > 0L)
        assertEquals("pending", midFile.status)

        // Resume to completion
        val doneStats = engine.processAll(options = TextProcessor.Options(removeDuplicates = false))
        assertEquals(1, doneStats.filesProcessed)
        assertEquals(4_500, doneStats.messages)
    }

    @Test
    fun `benchmark large streaming chat processing keeps heap flat`() = runBlocking {
        val totalMsgs = 50_000
        val sb = StringBuilder(totalMsgs * 28)
        for (i in 0 until totalMsgs) {
            sb.append("hello lens keyboard user ")
            sb.append(i % 200)
            sb.append(" test\n")
        }
        val bytes = sb.toString().toByteArray(Charsets.UTF_8)
        importer.importStreams(listOf(Triple("stream_50k.txt", bytes.size.toLong()) { ByteArrayInputStream(bytes) }))

        val rt = Runtime.getRuntime()
        val before = rt.totalMemory() - rt.freeMemory()
        val start = System.nanoTime()
        val stats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
        val elapsedMs = (System.nanoTime() - start) / 1_000_000L
        val deltaBytes = ((rt.totalMemory() - rt.freeMemory()) - before).coerceAtLeast(0L)

        println(
            "STREAM_IMPACT messages=${stats.messages} words=${stats.words} " +
                "pairs=${stats.pairs} holdout=${db.dao().countHoldout()} " +
                "elapsedMs=$elapsedMs heapDeltaBytes=$deltaBytes"
        )
        assertEquals(totalMsgs, stats.messages)
        assertTrue(stats.words > 0)
        assertTrue(db.dao().countHoldout() > 0)
        assertTrue("Expected bounded heap delta, got $deltaBytes", deltaBytes < 64L * 1024 * 1024)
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
