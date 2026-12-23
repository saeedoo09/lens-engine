package com.example

import com.example.engine.processing.EncodingDetector
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset

class EncodingDetectorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `detects utf8 utf8 bom utf16le utf16be and windows-1256 arabic`() {
        val utf8File = File(tmp.root, "u8.txt").apply { writeText("السلام عليكم hello", Charsets.UTF_8) }
        assertEquals(Charsets.UTF_8, EncodingDetector.detect(utf8File))

        val bomUtf8 = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "مرحبا".toByteArray(Charsets.UTF_8)
        assertEquals(Charsets.UTF_8, EncodingDetector.detect(bomUtf8))

        val utf16Le = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hello".toByteArray(Charsets.UTF_16LE)
        assertEquals(Charsets.UTF_16LE, EncodingDetector.detect(utf16Le))

        val utf16Be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "hello".toByteArray(Charsets.UTF_16BE)
        assertEquals(Charsets.UTF_16BE, EncodingDetector.detect(utf16Be))

        val win1256 = Charset.forName("windows-1256")
        val arLegacy = File(tmp.root, "ar1256.txt").apply {
            writeBytes("السلام عليكم يا صديقي كيف حالك اليوم".toByteArray(win1256))
        }
        assertEquals(win1256, EncodingDetector.detect(arLegacy))
    }
}
