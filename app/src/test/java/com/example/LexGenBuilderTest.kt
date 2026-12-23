package com.example

import com.example.engine.lens.LexBuilder
import com.example.engine.lens.LexGenBuilder
import com.example.engine.lens.LexPack
import com.example.engine.lens.LexReader
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.BufferedWriter
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.ByteBuffer
import java.util.zip.GZIPOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class LexGenBuilderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `withOwn inserts new words by count and promotes tier B to tier A`() {
        val base = listOf(
            "the\t240\tA",
            "rareword\t100\tB",
            "other\t50\tA"
        )
        val own = listOf(
            "mybrand\t180",
            "rareword\t120",
            "tailword\t10"
        )
        val merged = LexGenBuilder.withOwn(base, own)
        assertEquals(
            listOf(
                "the\t240\tA",
                "mybrand\t180\tA",
                "rareword\t120\tA",
                "other\t50\tA",
                "tailword\t10\tA"
            ),
            merged
        )
    }

    @Test
    fun `streaming builder produces byte-for-byte identical GLX1 output to reference LexBuilder`() {
        val srcDir = tmp.newFolder("parity_src")
        val outDir = tmp.newFolder("parity_out")
        val dictLines = listOf(
            "Hello\t220\tA",
            "hello\t200\tA",
            "world\t180\tB",
            "lens\t150\tA",
            "keyboard\t120\tB",
            "typing\t90\tA"
        )
        val ngramLines = listOf(
            "^\tHello\t12",
            "hello\tworld\t10",
            "hello\tworld\t15", // duplicate — MAX must win
            "hello\tworld\t3",
            "hello\tlens\t7",
            "hello\tworld\tkeyboard\t9",
            "hello\tworld\ttyping\t5"
        )
        File(srcDir, "dict_en.tsv").writeText(dictLines.joinToString("\n") + "\n")
        File(srcDir, "ngrams_en.tsv").writeText(ngramLines.joinToString("\n") + "\n")

        val refBytes = LexBuilder.fromText("en", dictLines.asSequence(), ngramLines.asSequence()).build()
        val built = LexGenBuilder.buildAll(outDir, listOf(srcDir)).single()
        val streamBytes = built.outputFile.readBytes()

        assertArrayEquals(refBytes, streamBytes)

        val refR = LexReader(ByteBuffer.wrap(refBytes))
        val strR = LexReader.map(built.outputFile)
        assertEquals(refR.size, strR.size)
        assertEquals(refR.normCount, strR.normCount)
        assertEquals(refR.pairCount, strR.pairCount)
        assertEquals(refR.tripleCount, strR.tripleCount)
    }

    @Test
    fun `buildAll follows directory override order gzip priority and LexPack roundtrip`() {
        val baseDir = tmp.newFolder("base")
        val overrideDir = tmp.newFolder("override")
        val outDir = tmp.newFolder("out")

        File(baseDir, "dict_en.tsv").writeText("hello\t200\tA\nworld\t150\tB\n")
        File(baseDir, "ngrams_en.tsv").writeText("hello\tworld\t8\n^\thello\t10\n")
        File(baseDir, "dict_ar.tsv.gz").writeBytes(gzip("السلام\t220\tA\nعليكم\t210\tA\n"))
        File(baseDir, "ngrams_ar.tsv.gz").writeBytes(gzip("السلام\tعليكم\t11\n"))

        File(overrideDir, "dict_en.tsv.gz").writeBytes(gzip("hello\t220\tA\nworld\t160\tB\nfriend\t100\tA\n"))
        File(overrideDir, "own_en.txt").writeText("world\t170\nlens\t180\n")

        val built = LexGenBuilder.buildAll(outDir, listOf(baseDir, overrideDir))
        assertEquals(listOf("ar", "en"), built.map { it.lang })

        val enResult = built.first { it.lang == "en" }
        assertEquals("dict_en.tsv.gz", enResult.dictSource)
        assertEquals(4, enResult.wordCount)
        assertEquals(2, enResult.ownWordCount)

        val enReader = LexReader.map(enResult.outputFile)
        val worldIdx = enReader.exact("world")
        assertTrue(worldIdx >= 0)
        assertEquals(0, enReader.tier(worldIdx))
        assertEquals(170, enReader.freq(worldIdx))
        assertTrue(enReader.exact("lens") >= 0)

        val arReader = LexReader.map(built.first { it.lang == "ar" }.outputFile)
        val salamU = arReader.find("السلام")
        assertTrue(salamU >= 0)
        var foundPair = false
        arReader.pairs(salamU) { idx, strength ->
            if (arReader.word(idx) == "عليكم" && strength == 11) foundPair = true
        }
        assertTrue(foundPair)

        val rawBytes = enResult.outputFile.readBytes()
        val packed = LexPack.pack(rawBytes)
        val unpackedFile = File(tmp.root, "en_unpacked.bin")
        LexPack.unpack(ByteArrayInputStream(packed), unpackedFile)
        assertTrue(rawBytes.contentEquals(unpackedFile.readBytes()))
        val unpackedReader = LexReader(ByteBuffer.wrap(unpackedFile.readBytes()))
        assertEquals(enReader.size, unpackedReader.size)
        assertNotNull(unpackedReader.word(0))
    }

    @Test
    fun `streaming builder handles large realistic gzipped dict and ngrams without heap blowup`() {
        val srcDir = tmp.newFolder("stress_src")
        val outDir = tmp.newFolder("stress_out")
        val wordCount = 60_000
        val bigramCount = 80_000
        val trigramCount = 40_000

        val dictGz = File(srcDir, "dict_en.tsv.gz")
        BufferedWriter(OutputStreamWriter(GZIPOutputStream(FileOutputStream(dictGz)), Charsets.UTF_8), 64 * 1024).use { w ->
            for (i in 0 until wordCount) {
                val freq = (250 - (i * 240 / wordCount)).coerceIn(1, 250)
                val tier = if (i < 20_000) "A" else "B"
                w.write("word$i\t$freq\t$tier\n")
            }
        }
        val ngGz = File(srcDir, "ngrams_en.tsv.gz")
        BufferedWriter(OutputStreamWriter(GZIPOutputStream(FileOutputStream(ngGz)), Charsets.UTF_8), 64 * 1024).use { w ->
            for (i in 0 until bigramCount) {
                val a = i % 5_000
                val b = (i * 7 + 3) % 10_000
                val s = (i % 12) + 1
                w.write("word$a\tword$b\t$s\n")
            }
            for (i in 0 until trigramCount) {
                val a = i % 1_000
                val b = (i * 5 + 1) % 2_000
                val c = (i * 11 + 7) % 10_000
                val s = (i % 10) + 1
                w.write("word$a\tword$b\tword$c\t$s\n")
            }
        }

        val built = LexGenBuilder.buildAll(
            outDir = outDir,
            sourceDirs = listOf(srcDir),
            workDir = tmp.newFolder("stress_work")
        ).single()

        println(
            "LEX_IMPACT words=${built.wordCount} norms=${built.normCount} " +
                "pairs=${built.pairCount} triples=${built.tripleCount} " +
                "dictGzBytes=${dictGz.length()} ngGzBytes=${ngGz.length()} " +
                "binBytes=${built.binBytes} buildMs=${built.buildTimeMs} " +
                "mapLoadMs=${built.loadTimeMs} heapDeltaBytes=${built.heapDeltaBytes}"
        )
        assertEquals(wordCount, built.wordCount)
        assertTrue(built.pairCount > 0)
        assertTrue(built.tripleCount > 0)
        // Ensure zero massive byte-array doubling bloat on heap
        assertTrue("Expected bounded heap delta, got ${built.heapDeltaBytes}", built.heapDeltaBytes < 64L * 1024 * 1024)
    }

    private fun gzip(text: String): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(text.toByteArray(Charsets.UTF_8)) }
        return bos.toByteArray()
    }
}
