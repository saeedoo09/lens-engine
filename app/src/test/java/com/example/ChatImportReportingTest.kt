package com.example

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.processing.ChatImporter
import com.example.engine.processing.ChatProcessorEngine
import com.example.engine.processing.TextProcessor
import com.example.ui.TrainerStateStore
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatImportReportingTest {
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
    fun `import report shows skipped files with reasons and warns for zero message files`() = runBlocking {
        val validText = "Hello from a valid plain chat file.\nSecond valid line here.\n"
        val punctuationOnly = "...\n---\n"
        val unknownJson = """{"foo":{"bar":1},"unrecognized":[{"blah":2}]}"""
        val validBytes = validText.toByteArray()
        val punctuationBytes = punctuationOnly.toByteArray()
        val unknownBytes = unknownJson.toByteArray()

        val summary = importer.importStreams(
            listOf(
                Triple("valid.txt", validBytes.size.toLong()) { ByteArrayInputStream(validBytes) },
                Triple("notes_only.txt", punctuationBytes.size.toLong()) { ByteArrayInputStream(punctuationBytes) },
                Triple("mystery.json", unknownBytes.size.toLong()) { ByteArrayInputStream(unknownBytes) },
                Triple("photo.png", 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) },
                Triple("broken.zip", 9L) { ByteArrayInputStream("not a zip".toByteArray()) },
                Triple("empty.txt", 0L) { ByteArrayInputStream(ByteArray(0)) }
            )
        )

        assertEquals(3, summary.addedFiles.size)
        assertEquals(3, summary.skippedInvalid)
        val skippedReasons = summary.skippedFiles.associate { it.name to it.reasonCode }
        assertEquals("unsupported_extension", skippedReasons["photo.png"])
        assertEquals("invalid_zip", skippedReasons["broken.zip"])
        assertEquals("empty_file", skippedReasons["empty.txt"])
        assertEquals(setOf("valid.txt", "notes_only.txt", "mystery.json"), summary.addedFiles.map { it.fileName }.toSet())

        val store = TrainerStateStore(ApplicationProvider.getApplicationContext<Context>())
        store.saveSkippedFiles(summary.skippedFiles)

        val stats = engine.processAll(TextProcessor.Options(removeDuplicates = false))
        assertEquals(2, stats.messages)
        val files = db.dao().getAllFiles().associateBy { it.fileName }
        val valid = files.getValue("valid.txt")
        val zero = files.getValue("notes_only.txt")
        val mystery = files.getValue("mystery.json")
        assertEquals("done", valid.status)
        assertEquals(2, valid.messageCount)
        assertNull(valid.errorCode)
        assertEquals("done", zero.status)
        assertEquals(0, zero.messageCount)
        assertEquals("zero_messages", zero.errorCode)
        assertEquals("unknown_json", mystery.format)
        assertEquals(0, mystery.messageCount)
        assertEquals("unknown_json", mystery.errorCode)

        store.updateProcessingSummary(
            files = db.dao().getAllFiles(),
            messages = stats.messages,
            duplicates = stats.duplicates,
            extractedWords = stats.words,
            extractedPairs = stats.pairs,
            holdoutCount = db.dao().countHoldout(),
            newWords = null,
            oldWords = null,
            newBigrams = 0,
            newTrigrams = 0,
            arPercent = null,
            enPercent = null,
            chatLangStats = JSONArray(),
            history = emptyList()
        )
        val state = JSONObject(store.buildStateJson())
        val skippedJson = state.getJSONArray("skippedFiles")
        val reportedSkips = (0 until skippedJson.length()).associate { i ->
            val obj = skippedJson.getJSONObject(i)
            obj.getString("name") to obj.getString("reasonCode")
        }
        assertEquals(skippedReasons, reportedSkips)

        val filesJson = state.getJSONArray("importedFiles")
        val reportedFiles = (0 until filesJson.length()).map { filesJson.getJSONObject(it) }
        val reportedZero = reportedFiles.single { it.getString("name") == "notes_only.txt" }
        assertEquals("plain_txt", reportedZero.getString("format"))
        assertEquals(0, reportedZero.getInt("messages"))
        assertEquals("zero_messages", reportedZero.getString("errorCode"))
        val reportedValid = reportedFiles.single { it.getString("name") == "valid.txt" }
        assertEquals("plain_txt", reportedValid.getString("format"))
        assertEquals(2, reportedValid.getInt("messages"))
        assertEquals("", reportedValid.getString("errorCode"))
    }
}
