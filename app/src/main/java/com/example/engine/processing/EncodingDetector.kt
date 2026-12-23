package com.example.engine.processing

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Detects text encoding from BOM and a small sample prefix without loading the whole file.
 * Supports UTF-8, UTF-16LE, UTF-16BE, and legacy Arabic Windows-1256 exports.
 */
object EncodingDetector {
    private val SAMPLE_BYTES = 16 * 1024
    private val WIN_1256: Charset = Charset.forName("windows-1256")

    fun detect(file: File): Charset {
        if (!file.isFile || file.length() == 0L) return Charsets.UTF_8
        val sample = ByteArray(minOf(SAMPLE_BYTES.toLong(), file.length()).toInt())
        val read = BufferedInputStream(FileInputStream(file), 8192).use { it.read(sample) }
        if (read <= 0) return Charsets.UTF_8
        return detect(sample, read)
    }

    fun detect(sample: ByteArray, length: Int = sample.size): Charset {
        if (length >= 3 &&
            (sample[0].toInt() and 0xFF) == 0xEF &&
            (sample[1].toInt() and 0xFF) == 0xBB &&
            (sample[2].toInt() and 0xFF) == 0xBF
        ) return Charsets.UTF_8

        if (length >= 2) {
            val b0 = sample[0].toInt() and 0xFF
            val b1 = sample[1].toInt() and 0xFF
            if (b0 == 0xFF && b1 == 0xFE) return Charsets.UTF_16LE
            if (b0 == 0xFE && b1 == 0xFF) return Charsets.UTF_16BE
        }

        // Strict UTF-8 decode check (tolerating a split multibyte sequence at sample boundary)
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val checkLen = if (length == SAMPLE_BYTES) {
            trimIncompleteUtf8Tail(sample, length)
        } else {
            length
        }
        val validUtf8 = runCatching {
            decoder.decode(ByteBuffer.wrap(sample, 0, checkLen))
            true
        }.getOrDefault(false)
        if (validUtf8) return Charsets.UTF_8

        // Non-UTF-8 bytes in Arabic exports are almost always Windows-1256 (even in very short snippets)
        var arabicHighBytes = 0
        var totalHighBytes = 0
        for (i in 0 until length) {
            val v = sample[i].toInt() and 0xFF
            if (v >= 0x80) {
                totalHighBytes++
                if (v in 0xC1..0xED) arabicHighBytes++
            }
        }
        return if (arabicHighBytes >= 3 || (totalHighBytes > 0 && arabicHighBytes * 5 >= totalHighBytes * 2)) {
            WIN_1256
        } else {
            Charsets.ISO_8859_1
        }
    }

    private fun trimIncompleteUtf8Tail(buf: ByteArray, len: Int): Int {
        var end = len
        var back = 0
        while (end > 0 && back < 4 && (buf[end - 1].toInt() and 0xC0) == 0x80) {
            end--
            back++
        }
        if (end > 0 && back < 4) {
            val lead = buf[end - 1].toInt() and 0xFF
            val expected = when {
                lead and 0xE0 == 0xC0 -> 2
                lead and 0xF0 == 0xE0 -> 3
                lead and 0xF8 == 0xF0 -> 4
                else -> 1
            }
            if (back + 1 < expected) return end - 1
        }
        return len
    }
}
