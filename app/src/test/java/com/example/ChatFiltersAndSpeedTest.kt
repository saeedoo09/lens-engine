package com.example

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.data.TrainerDatabase
import com.example.engine.export.ExportManager
import com.example.engine.lens.LexBuilder
import com.example.engine.port.EnginePort
import com.example.engine.port.TrainedLexiconStore
import com.example.engine.processing.ChatImporter
import com.example.engine.processing.ChatProcessorEngine
import com.example.engine.processing.SenderScanner
import com.example.engine.processing.TextProcessor
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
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
import java.nio.ByteBuffer
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatFiltersAndSpeedTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun newDb(): TrainerDatabase = Room.inMemoryDatabaseBuilder(
        ApplicationProvider.getApplicationContext(),
        TrainerDatabase::class.java
    ).allowMainThreadQueries().build()

    @Test
    fun `sender filter keeps only selected senders excludes senderless files and skips unknown json`() = runBlocking {
        val db = newDb()
        try {
            val importer = ChatImporter(tmp.newFolder("chats_sf"), db)
            val waGroup = """
                12/20/26, 4:15 PM - PromoBot: Buy cheap deals now
                12/20/26, 4:16 PM - Omar: سلام يا شباب عاملين ايه
                12/20/26, 4:17 PM - Ali: كله تمام يا عمر
                12/20/26, 4:18 PM - Omar: هشوفكم بكرة الصبح
            """.trimIndent().toByteArray(Charsets.UTF_8)
            val noSender = "random notes without any sender name\nsecond line here\n".toByteArray(Charsets.UTF_8)
            val mystery = """{"weird":true,"records":[{"x":1}]}""".toByteArray(Charsets.UTF_8)
            val fakeZip = "not a zip".toByteArray(Charsets.UTF_8)

            val summary = importer.importStreams(
                listOf(
                    Triple("group.txt", waGroup.size.toLong()) { ByteArrayInputStream(waGroup) },
                    Triple("notes.txt", noSender.size.toLong()) { ByteArrayInputStream(noSender) },
                    Triple("mystery.json", mystery.size.toLong()) { ByteArrayInputStream(mystery) },
                    Triple("bad.zip", fakeZip.size.toLong()) { ByteArrayInputStream(fakeZip) },
                    Triple("empty.txt", 0L) { ByteArrayInputStream(ByteArray(0)) },
                    Triple("pic.jpg", 4L) { ByteArrayInputStream(byteArrayOf(1, 2, 3, 4)) }
                )
            )

            assertEquals(3, summary.addedFiles.size)
            val reasons = summary.skippedFiles.associate { it.name to it.reasonCode }
            assertEquals("invalid_zip", reasons["bad.zip"])
            assertEquals("empty_file", reasons["empty.txt"])
            assertEquals("unsupported_extension", reasons["pic.jpg"])

            val allFiles = db.dao().getAllFiles()
            val scan = SenderScanner.scan(allFiles)
            assertEquals(2, scan.senders.first { it.name == "Omar" }.count)
            assertEquals(1, scan.senders.first { it.name == "PromoBot" }.count)
            assertEquals(1, scan.senders.first { it.name == "Ali" }.count)
            assertEquals(listOf("notes.txt"), scan.filesWithoutSenders.map { it.name })

            val notesId = allFiles.first { it.fileName == "notes.txt" }.id
            val stats = ChatProcessorEngine(db).processAll(
                options = TextProcessor.Options(removeDuplicates = false),
                allowedSenders = setOf("Omar"),
                excludedFileIds = setOf(notesId)
            )
            assertEquals(2, stats.messages)
            val after = db.dao().getAllFiles().associateBy { it.fileName }
            assertEquals("excluded", after["notes.txt"]!!.errorCode)
            assertEquals("unknown_json", after["mystery.json"]!!.errorCode)
            assertEquals(0, after["mystery.json"]!!.messageCount)
            assertEquals(2, after["group.txt"]!!.messageCount)
        } finally {
            db.close()
        }
    }

    @Test
    fun `repeat cap applies only to long messages or senders other than me while short replies keep real frequency`() = runBlocking {
        val wa = """
            12/20/26, 4:01 PM - Omar: تمام يا صاحبي
            12/20/26, 4:02 PM - Omar: تمام يا صاحبي
            12/20/26, 4:03 PM - Omar: تمام يا صاحبي
            12/20/26, 4:04 PM - Omar: تمام يا صاحبي
            12/20/26, 4:05 PM - Omar: تمام يا صاحبي
            12/20/26, 4:06 PM - Omar: تمام يا صاحبي
            12/20/26, 4:07 PM - Omar: buy best promo discount right now today
            12/20/26, 4:08 PM - Omar: buy best promo discount right now today
            12/20/26, 4:09 PM - Omar: buy best promo discount right now today
            12/20/26, 4:10 PM - Omar: buy best promo discount right now today
            12/20/26, 4:11 PM - Omar: buy best promo discount right now today
            12/20/26, 4:12 PM - Ali: ok bro
            12/20/26, 4:13 PM - Ali: ok bro
            12/20/26, 4:14 PM - Ali: ok bro
            12/20/26, 4:15 PM - Ali: ok bro
            12/20/26, 4:16 PM - Ali: ok bro
        """.trimIndent().toByteArray(Charsets.UTF_8)

        // 1) onlyMyMessages = false, my name = Omar:
        //    - Omar's 3-word reply "تمام يا صاحبي": all 6 kept (real frequency!)
        //    - Omar's 7-word message: capped at 3 kept, 2 dropped
        //    - Ali's 2-word reply "ok bro" (other sender): capped at 3 kept, 2 dropped
        //    Verify BOTH optimized and baseline SQL paths produce identical output.
        val dbOpt = newDb()
        val dbBase = newDb()
        try {
            ChatImporter(tmp.newFolder("chats_rep_opt"), dbOpt).importStreams(
                listOf(Triple("wa.txt", wa.size.toLong()) { ByteArrayInputStream(wa) })
            )
            ChatImporter(tmp.newFolder("chats_rep_base"), dbBase).importStreams(
                listOf(Triple("wa.txt", wa.size.toLong()) { ByteArrayInputStream(wa) })
            )
            val opts = TextProcessor.Options(removeDuplicates = false)
            val sOpt = ChatProcessorEngine(dbOpt).processAll(
                options = opts,
                allowedSenders = setOf("Omar"),
                onlyMyMessages = false,
                useOptimizedSql = true
            )
            val sBase = ChatProcessorEngine(dbBase).processAll(
                options = opts,
                allowedSenders = setOf("Omar"),
                onlyMyMessages = false,
                useOptimizedSql = false
            )
            assertEquals(sBase, sOpt)
            assertEquals(12, sOpt.messages)
            assertEquals(4, sOpt.duplicates)
            assertEquals(6, dbOpt.dao().getTopWords("ar", 1, 100).first { it.word == "تمام" }.count)
            assertEquals(3, dbOpt.dao().getTopWords("en", 1, 100).first { it.word == "ok" }.count)
            assertEquals(3, dbOpt.dao().getTopWords("en", 1, 100).first { it.word == "promo" }.count)

            // 2) onlyMyMessages = true: Ali is dropped completely; Omar's short reply keeps 6, long capped at 3
            val sOnly = ChatProcessorEngine(dbOpt).processAll(
                options = opts,
                resetFirst = true,
                allowedSenders = setOf("Omar"),
                onlyMyMessages = true,
                useOptimizedSql = true
            )
            assertEquals(9, sOnly.messages)
            assertEquals(2, sOnly.duplicates)
            assertEquals(6, dbOpt.dao().getTopWords("ar", 1, 100).first { it.word == "تمام" }.count)
            assertTrue(dbOpt.dao().getTopWords("en", 1, 100).none { it.word == "ok" })
            assertEquals(3, dbOpt.dao().getTopWords("en", 1, 100).first { it.word == "promo" }.count)
        } finally {
            dbOpt.close()
            dbBase.close()
        }
    }

    @Test
    fun `short replies without selected sender are not capped globally while long messages are capped at 3`() = runBlocking {
        val db = newDb()
        try {
            val importer = ChatImporter(tmp.newFolder("chats_short_global"), db)
            val content = buildString {
                repeat(6) { append("buy best promo discount right now\n") } // 6 words -> capped at 3
                repeat(5) { append("تمام جدا\n") } // 2 words -> kept all 5
            }.toByteArray(Charsets.UTF_8)
            importer.importStreams(listOf(Triple("notes.txt", content.size.toLong()) { ByteArrayInputStream(content) }))

            val stats = ChatProcessorEngine(db).processAll(
                options = TextProcessor.Options(removeDuplicates = false)
            )
            assertEquals(8, stats.messages)
            assertEquals(3, stats.duplicates)
            assertEquals(5, db.dao().getTopWords("ar", 1, 100).first { it.word == "تمام" }.count)
            assertEquals(3, db.dao().getTopWords("en", 1, 100).first { it.word == "promo" }.count)
        } finally {
            db.close()
        }
    }

    @Test
    fun `optimized sql path produces identical output to baseline and reports stage timings`() = runBlocking {
        val lines = buildString {
            for (i in 0 until 10_000) {
                val sender = if (i % 2 == 0) "Omar" else "Ali"
                append("12/20/26, 4:15 PM - $sender: hello lens keyboard word ${i % 150} friend\n")
            }
        }.toByteArray(Charsets.UTF_8)
        val zipBos = ByteArrayOutputStream()
        ZipOutputStream(zipBos).use { zos ->
            zos.putNextEntry(ZipEntry("bench.txt"))
            zos.write(lines)
            zos.closeEntry()
        }
        val zipBytes = zipBos.toByteArray()

        val dbBaseline = newDb()
        val dbOpt = newDb()
        try {
            val impBase = ChatImporter(tmp.newFolder("chats_base"), dbBaseline)
            val impOpt = ChatImporter(tmp.newFolder("chats_opt"), dbOpt)
            val tZip0 = System.nanoTime()
            impOpt.importStreams(listOf(Triple("bench.zip", zipBytes.size.toLong()) { ByteArrayInputStream(zipBytes) }))
            val unzipMs = (System.nanoTime() - tZip0) / 1_000_000L
            impBase.importStreams(listOf(Triple("bench.zip", zipBytes.size.toLong()) { ByteArrayInputStream(zipBytes) }))

            val opts = TextProcessor.Options(cleanText = true, removeEmpty = true, removeDuplicates = true, keepDiacritics = true)
            val engBase = ChatProcessorEngine(dbBaseline)
            val engOpt = ChatProcessorEngine(dbOpt)

            val statsBase = engBase.processAll(options = opts, useOptimizedSql = false)
            val statsOpt = engOpt.processAll(options = opts, useOptimizedSql = true)

            assertEquals(statsBase, statsOpt)
            assertEquals(dbBaseline.dao().getTopWords("en", 1, 50_000), dbOpt.dao().getTopWords("en", 1, 50_000))
            assertEquals(dbBaseline.dao().getTopBigrams("en", 1, 50_000), dbOpt.dao().getTopBigrams("en", 1, 50_000))
            assertEquals(dbBaseline.dao().getTopTrigrams("en", 1, 50_000), dbOpt.dao().getTopTrigrams("en", 1, 50_000))
            assertEquals(dbBaseline.dao().countHoldout(), dbOpt.dao().countHoldout())

            // Measure export and evaluation timings on the same synthetic dataset
            val tExp0 = System.nanoTime()
            val trainedDir = tmp.newFolder("trained_bench").apply {
                File(this, "trained_en.tsv").writeText("hello\t3\nfriend\t2\n")
                File(this, "seed_en.tsv").writeText("hello\tlens\t5\n")
            }
            ExportManager.writeExportZip(ByteArrayOutputStream(), trainedDir, null, allowQualityOverride = true)
            val exportMs = (System.nanoTime() - tExp0) / 1_000_000L

            val tEval0 = System.nanoTime()
            val lex = com.example.engine.lens.LexReader(ByteBuffer.wrap(LexBuilder("en").apply {
                word("hello", 100, 0)
                word("lens", 80, 0)
            }.build()))
            val overlay = TrainedLexiconStore.loadFromDir("en", trainedDir)
            EnginePort("en", lex, overlay).evaluate(dbOpt.dao().getHoldoutByLang("en", 5_000))
            val evalMs = (System.nanoTime() - tEval0) / 1_000_000L

            val b = engBase.lastTiming!!
            val o = engOpt.lastTiming!!
            println(
                "BENCH_PARITY_OK unzipMs=$unzipMs " +
                    "baseline(total=${b.totalMs}ms parse=${b.parseMs}ms tok=${b.tokenizeMs}ms db=${b.dbWriteMs}ms) " +
                    "optimized(total=${o.totalMs}ms parse=${o.parseMs}ms tok=${o.tokenizeMs}ms db=${o.dbWriteMs}ms) " +
                    "exportMs=$exportMs evalMs=$evalMs msgs=${statsOpt.messages} dups=${statsOpt.duplicates}"
            )
            assertTrue(statsOpt.messages > 0)
        } finally {
            dbBaseline.close()
            dbOpt.close()
        }
    }
}
