package com.example.engine.processing

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Extensible streaming chat parser registry.
 * Every parser streams messages one by one without loading whole files into memory.
 */
interface ChatParser {
    val id: String
    fun canParse(fileName: String, sampleLines: List<String>): Boolean
    fun parse(
        file: File,
        charset: Charset,
        skipLines: Long = 0L,
        isCancelled: () -> Boolean,
        onMessage: (message: String, cursorLine: Long) -> Unit
    )
}

object ChatParserRegistry {
    private val parsers: MutableList<ChatParser> = mutableListOf(
        WhatsAppTxtParser(),
        InstagramJsonParser(),
        ChatGptJsonParser(),
        ClaudeJsonParser(),
        TelegramJsonParser(),
        GenericJsonParser(),
        UnknownJsonParser(),
        PlainTxtParser()
    )

    fun register(parser: ChatParser) {
        parsers.add(0, parser)
    }

    fun selectParser(file: File, charset: Charset): ChatParser {
        val sample = readSampleLines(file, charset)
        return parsers.firstOrNull { it.canParse(file.name, sample) } ?: PlainTxtParser()
    }

    internal fun readSampleLines(
        file: File,
        charset: Charset,
        maxChars: Int = 128 * 1024,
        maxLines: Int = 512
    ): List<String> {
        val out = ArrayList<String>(32)
        openBomStrippedReader(file, charset, 16 * 1024).use { r ->
            val buf = CharArray(4096)
            val current = StringBuilder()
            var total = 0
            while (out.size < maxLines && total < maxChars) {
                val want = minOf(buf.size, maxChars - total)
                val n = r.read(buf, 0, want)
                if (n < 0) break
                total += n
                var i = 0
                while (i < n && out.size < maxLines) {
                    val c = buf[i++]
                    if (c == '\n') {
                        out += current.toString().trimEnd('\r')
                        current.setLength(0)
                    } else {
                        current.append(c)
                    }
                }
            }
            if (out.size < maxLines && current.isNotEmpty()) out += current.toString().trimEnd('\r')
        }
        return out
    }
}

class WhatsAppTxtParser : ChatParser {
    override val id = "whatsapp_txt"

    // Applied after normalizing Arabic/Persian digits, Arabic comma, spaces and bidi marks.
    // Matches Android ("12/20/26, 4:15 PM - Sender: msg") and iOS ("[20/12/2026, 16:15:02] Sender: msg").
    private val headerRegex = Regex(
        """^(?:\[[0-9]{1,4}[./-][0-9]{1,2}[./-][0-9]{1,4},?[\s]+[0-9]{1,2}:[0-9]{2}(?::[0-9]{2})?(?:[\s]*[APMapmصم]{1,2}\.?)?\][\s]+|[0-9]{1,4}[./-][0-9]{1,2}[./-][0-9]{1,4},?[\s]+[0-9]{1,2}:[0-9]{2}(?::[0-9]{2})?(?:[\s]*[APMapmصم]{1,2}\.?)?[\s]*[-–][\s]*)(.*)$"""
    )
    private val systemNoise = listOf(
        "<media omitted>",
        "image omitted",
        "video omitted",
        "audio omitted",
        "sticker omitted",
        "document omitted",
        "gif omitted",
        "this message was deleted",
        "you deleted this message",
        "messages and calls are end-to-end encrypted",
        "null",
        "تم حذف هذه الرسالة",
        "الوسائط غير مضمنة",
        "الرسائل والمكالمات مشفرة تمامًا بين الطرفين"
    )

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".txt")) return false
        return sampleLines.any { line ->
            val normalized = normalizeHeaderLine(line)
            headerRegex.matches(normalized.text) &&
                (normalized.text.contains(',') || normalized.text.startsWith('['))
        }
    }

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        var lineNo = 0L
        var lastConsumedLine = 0L
        val current = StringBuilder()
        fun emit() {
            if (current.isEmpty()) return
            val msg = current.toString().trim()
            current.setLength(0)
            val low = msg.lowercase().replace("\u200E", "").replace("\u200F", "").trim()
            if (msg.isNotEmpty() && systemNoise.none { low.contains(it) }) {
                onMessage(msg, lastConsumedLine)
            }
        }

        openBomStrippedReader(file, charset, 32 * 1024).use { r ->
            while (true) {
                if (isCancelled()) return
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines) continue
                val normalized = normalizeHeaderLine(line)
                val m = headerRegex.matchEntire(normalized.text)
                if (m != null) {
                    emit()
                    val bodyNorm = m.groupValues[1]
                    val bodyNormStart = normalized.text.length - bodyNorm.length
                    val colonIdx = bodyNorm.indexOf(": ")
                    if (colonIdx >= 0) {
                        val rawStartNorm = bodyNormStart + colonIdx + 2
                        val rawStart = normalized.originalIndex(rawStartNorm, line.length)
                        current.append(line.substring(rawStart))
                        lastConsumedLine = lineNo
                    }
                } else if (current.isNotEmpty()) {
                    current.append('\n').append(line)
                    lastConsumedLine = lineNo
                }
            }
            emit()
        }
    }
}

class PlainTxtParser : ChatParser {
    override val id = "plain_txt"

    private val leadingTimestamp = Regex("""^\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}(?::\d{2})?\s*[-:]?\s*""")
    private val senderPrefixRegex = Regex("""^([^:\n]{1,30}):\s+""")
    private val commonLabels = setOf(
        "word", "note", "notes", "todo", "tip", "warning", "important", "time", "date",
        "from", "to", "subject", "summary", "title", "question", "answer", "example",
        "definition", "meaning", "translation", "url", "link", "file", "code", "error"
    )

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean = true

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        val hasSenders = clearlyHasSenderNames(file, charset)
        var lineNo = 0L
        openBomStrippedReader(file, charset, 32 * 1024).use { r ->
            while (!isCancelled()) {
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines || line.isBlank()) continue
                val msg = if (hasSenders) {
                    val withoutTs = leadingTimestamp.replace(line, "")
                    senderPrefixRegex.replace(withoutTs, "").trim()
                } else {
                    line.trim()
                }
                if (msg.isNotEmpty()) onMessage(msg, lineNo)
            }
        }
    }

    private fun clearlyHasSenderNames(file: File, charset: Charset): Boolean {
        var nonBlank = 0
        var prefixed = 0
        val senders = HashSet<String>()
        openBomStrippedReader(file, charset, 16 * 1024).use { r ->
            while (nonBlank < 400) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                nonBlank++
                val name = senderName(line) ?: continue
                prefixed++
                senders += name.lowercase()
            }
        }
        return prefixed >= 2 && senders.size >= 2 && prefixed * 5 >= nonBlank * 2
    }

    private fun senderName(line: String): String? {
        val withoutTs = leadingTimestamp.replace(line, "")
        val m = senderPrefixRegex.find(withoutTs) ?: return null
        val name = m.groupValues[1].trim()
        if (name.isEmpty() || name.length > 30) return null
        if (name.any { it.isDigit() } || name.contains("://")) return null
        if (name.none { it.isLetter() }) return null
        if (name.lowercase() in commonLabels) return null
        return name
    }
}

internal fun readFlexibleText(reader: JsonReader): String? = when (reader.peek()) {
    JsonToken.STRING -> reader.nextString()
    JsonToken.BEGIN_ARRAY -> {
        val sb = StringBuilder()
        reader.beginArray()
        while (reader.hasNext()) {
            if (reader.peek() == JsonToken.NULL) {
                reader.skipValue()
            } else {
                val part = readFlexibleText(reader)
                if (part != null) sb.append(part)
            }
        }
        reader.endArray()
        sb.toString()
    }
    JsonToken.BEGIN_OBJECT -> {
        val sb = StringBuilder()
        reader.beginObject()
        while (reader.hasNext()) {
            if (reader.nextName() == "text") {
                val part = readFlexibleText(reader)
                if (part != null) sb.append(part)
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
        sb.toString()
    }
    else -> {
        reader.skipValue()
        null
    }
}

internal fun openBomStrippedReader(file: File, charset: Charset, bufferSize: Int): BufferedReader {
    val buffered = BufferedReader(
        InputStreamReader(BufferedInputStream(FileInputStream(file), bufferSize), charset),
        bufferSize
    )
    buffered.mark(2)
    val first = buffered.read()
    if (first != '\uFEFF'.code && first != -1) {
        buffered.reset()
    }
    return buffered
}

private class NormalizedHeaderLine(
    val text: String,
    private val originalIndices: IntArray
) {
    fun originalIndex(normalizedIndex: Int, originalLength: Int): Int =
        if (normalizedIndex in originalIndices.indices) originalIndices[normalizedIndex] else originalLength
}

private fun isBidiOrFormatMark(c: Char): Boolean =
    c == '\u200B' || c == '\u200C' || c == '\u200D' || c == '\u200E' || c == '\u200F' ||
        c == '\u061C' || c == '\uFEFF' ||
        c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

private fun normalizeHeaderLine(line: String): NormalizedHeaderLine {
    val sb = StringBuilder(line.length)
    val indices = ArrayList<Int>(line.length)
    for (i in line.indices) {
        val c = line[i]
        if (isBidiOrFormatMark(c)) continue
        val mapped = when (c) {
            in '\u0660'..'\u0669' -> '0' + (c - '\u0660')
            in '\u06F0'..'\u06F9' -> '0' + (c - '\u06F0')
            '\u060C' -> ','
            '\u00A0', '\u202F' -> ' '
            else -> c
        }
        sb.append(mapped)
        indices += i
    }
    return NormalizedHeaderLine(sb.toString(), indices.toIntArray())
}

private val CP1252: Charset = runCatching { Charset.forName("windows-1252") }.getOrDefault(Charsets.ISO_8859_1)

/**
 * Repairs common UTF-8-as-Latin-1/Windows-1252 mojibake such as Ù…Ø±ØØ¨Ø§ -> مرحبا.
 * Only accepts a round-trip when it reduces suspicious mojibake characters.
 */
internal fun repairMojibake(text: String): String {
    if (text.isEmpty()) return text
    val originalScore = mojibakeScore(text)
    if (originalScore == 0) return text
    var best: String? = null
    var bestScore = originalScore
    for (cs in listOf(CP1252, Charsets.ISO_8859_1)) {
        val bytes = encodeStrict(text, cs) ?: continue
        val decoded = decodeUtf8Strict(bytes) ?: continue
        if (decoded == text) continue
        val score = mojibakeScore(decoded)
        if (score < bestScore) {
            best = decoded
            bestScore = score
        }
    }
    return best ?: text
}

private fun mojibakeScore(text: String): Int {
    var score = 0
    for (c in text) {
        if (c == '\u00C3' || c == '\u00C2' || c == '\u00D8' || c == '\u00D9' ||
            c == '\u00D0' || c == '\u00D1' || c == '\uFFFD'
        ) score++
    }
    if (text.contains("â€")) score++
    if (text.contains("ï»¿")) score++
    return score
}

private fun encodeStrict(text: String, charset: Charset): ByteArray? {
    val encoder = charset.newEncoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching {
        val buf = encoder.encode(CharBuffer.wrap(text))
        ByteArray(buf.remaining()).also { buf.get(it) }
    }.getOrNull()
}

private fun decodeUtf8Strict(bytes: ByteArray): String? {
    val decoder = Charsets.UTF_8.newDecoder()
        .onMalformedInput(CodingErrorAction.REPORT)
        .onUnmappableCharacter(CodingErrorAction.REPORT)
    return runCatching { decoder.decode(ByteBuffer.wrap(bytes)).toString() }.getOrNull()
}
