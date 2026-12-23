package com.example

import com.example.engine.io.SafeZipExtractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class SafeZipExtractorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `extracts valid zip safely`() {
        val bytes = buildZip(
            "GlassKeyboard-main/Dictionary.kt" to "class Dictionary {}".toByteArray(),
            "GlassKeyboard-main/tools/lexicon/data/dict_en.tsv" to "hello\t200\tA\n".toByteArray()
        )
        val dest = File(tmp.root, "out")
        val res = SafeZipExtractor.extract(
            input = ByteArrayInputStream(bytes),
            destDir = dest,
            limits = SafeZipExtractor.Limits(maxFiles = 20, maxTotalBytes = 1024 * 1024)
        )
        assertEquals(2, res.fileCount)
        assertTrue(File(dest, "GlassKeyboard-main/Dictionary.kt").isFile)
        assertTrue(File(dest, "GlassKeyboard-main/tools/lexicon/data/dict_en.tsv").isFile)
    }

    @Test(expected = SafeZipExtractor.ZipSlipException::class)
    fun `blocks parent traversal zip slip`() {
        val bytes = buildZip("../evil.txt" to "bad".toByteArray())
        val dest = File(tmp.root, "slip_out")
        SafeZipExtractor.extract(
            input = ByteArrayInputStream(bytes),
            destDir = dest,
            limits = SafeZipExtractor.Limits(maxFiles = 10, maxTotalBytes = 1024 * 1024)
        )
    }

    @Test(expected = SafeZipExtractor.ZipSlipException::class)
    fun `blocks absolute path entry`() {
        val bytes = buildZip("/etc/passwd" to "bad".toByteArray())
        val dest = File(tmp.root, "abs_out")
        SafeZipExtractor.extract(
            input = ByteArrayInputStream(bytes),
            destDir = dest,
            limits = SafeZipExtractor.Limits(maxFiles = 10, maxTotalBytes = 1024 * 1024)
        )
    }

    @Test(expected = SafeZipExtractor.ZipBombException::class)
    fun `blocks archive exceeding max file count`() {
        val bytes = buildZip(
            "a.txt" to "1".toByteArray(),
            "b.txt" to "2".toByteArray(),
            "c.txt" to "3".toByteArray()
        )
        val dest = File(tmp.root, "many_out")
        SafeZipExtractor.extract(
            input = ByteArrayInputStream(bytes),
            destDir = dest,
            limits = SafeZipExtractor.Limits(maxFiles = 2, maxTotalBytes = 1024 * 1024)
        )
    }

    @Test
    fun `blocks archive exceeding max extracted bytes and cleans up`() {
        val big = ByteArray(4096) { 'a'.code.toByte() }
        val bytes = buildZip("big.txt" to big)
        val dest = File(tmp.root, "big_out")
        var threw = false
        try {
            SafeZipExtractor.extract(
                input = ByteArrayInputStream(bytes),
                destDir = dest,
                limits = SafeZipExtractor.Limits(maxFiles = 10, maxTotalBytes = 1024)
            )
        } catch (_: SafeZipExtractor.ZipBombException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(dest.exists())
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
