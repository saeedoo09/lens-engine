package com.example.engine.processing

import android.util.JsonReader
import android.util.JsonToken
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.nio.charset.Charset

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
        TelegramJsonParser(),
        GenericJsonParser(),
        PlainTxtParser()
    )

    fun register(parser: ChatParser) {
        parsers.add(0, parser)
    }

    fun selectParser(file: File, charset: Charset): ChatParser {
        val sample = ArrayList<String>(12)
        BufferedReader(openBomStrippedReader(file, charset, 8192), 8192).use { r ->
            repeat(12) {
                val line = r.readLine() ?: return@use
                sample += line
            }
        }
        return parsers.firstOrNull { it.canParse(file.name, sample) } ?: PlainTxtParser()
    }
}

class WhatsAppTxtParser : ChatParser {
    override val id = "whatsapp_txt"

    // Matches Android ("12/20/26, 4:15 PM - Sender: msg", incl. U+202F) and iOS ("[20/12/2026, 16:15:02] Sender: msg")
    private val headerRegex = Regex(
        """^[\u200E\u200F\uFEFF]*(?:\[\d{1,4}[./-]\d{1,2}[./-]\d{1,4},?[\s\u00A0\u202F]+\d{1,2}:\d{2}(?::\d{2})?(?:[\s\u00A0\u202F]*[APMapmصم]{1,2}\.?)?\][\s\u00A0\u202F]+|\d{1,4}[./-]\d{1,2}[./-]\d{1,4},?[\s\u00A0\u202F]+\d{1,2}:\d{2}(?::\d{2})?(?:[\s\u00A0\u202F]*[APMapmصم]{1,2}\.?)?[\s\u00A0\u202F]*[-–][\s\u00A0\u202F]*)(.*)$"""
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
            headerRegex.matches(line) && (line.contains(',') || line.trimStart('\u200E', '\u200F', '\uFEFF').startsWith('['))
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
        val current = StringBuilder()
        fun emit() {
            if (current.isEmpty()) return
            val msg = current.toString().trim()
            current.setLength(0)
            val low = msg.lowercase().replace("\u200E", "").replace("\u200F", "").trim()
            if (msg.isNotEmpty() && systemNoise.none { low.contains(it) }) {
                onMessage(msg, lineNo)
            }
        }

        BufferedReader(InputStreamReader(BufferedInputStream(FileInputStream(file), 32 * 1024), charset), 32 * 1024).use { r ->
            while (true) {
                if (isCancelled()) return
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines) continue
                val m = headerRegex.matchEntire(line)
                if (m != null) {
                    emit()
                    val body = m.groupValues[1]
                    val colonIdx = body.indexOf(": ")
                    if (colonIdx >= 0) {
                        current.append(body.substring(colonIdx + 2))
                    }
                } else if (current.isNotEmpty()) {
                    current.append('\n').append(line)
                }
            }
            emit()
        }
    }
}

class TelegramJsonParser : ChatParser {
    override val id = "telegram_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        return joined.contains("\"messages\"") && (joined.contains("\"type\"") || joined.contains("\"from\"") || joined.contains("\"date\""))
    }

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        var index = 0L
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return
            reader.beginObject()
            while (reader.hasNext() && !isCancelled()) {
                when (reader.nextName()) {
                    "messages" -> {
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            reader.beginArray()
                            while (reader.hasNext() && !isCancelled()) {
                                val msg = readTelegramMessage(reader)
                                index++
                                if (index > skipLines && !msg.isNullOrBlank()) {
                                    onMessage(msg, index)
                                }
                            }
                            reader.endArray()
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
    }

    private fun readTelegramMessage(reader: JsonReader): String? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var type: String? = null
        var text: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> type = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                "text" -> text = readFlexibleText(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return if (type == null || type == "message") text else null
    }
}

class GenericJsonParser : ChatParser {
    override val id = "generic_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean =
        fileName.lowercase().endsWith(".json")

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        var index = 0L
        val firstNonWs = readFirstNonWhitespace(file, charset)
        if (firstNonWs == '[') {
            JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
                reader.isLenient = true
                reader.beginArray()
                while (reader.hasNext() && !isCancelled()) {
                    val msg = readGenericElement(reader)
                    index++
                    if (index > skipLines && !msg.isNullOrBlank()) onMessage(msg, index)
                }
                reader.endArray()
            }
            return
        }

        // Try single root object with messages/data array, else JSONL fallback
        val parsedRoot = runCatching {
            JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
                reader.isLenient = true
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return@use false
                reader.beginObject()
                var foundArray = false
                while (reader.hasNext() && !isCancelled()) {
                    val name = reader.nextName()
                    if ((name == "messages" || name == "data" || name == "items") && reader.peek() == JsonToken.BEGIN_ARRAY) {
                        foundArray = true
                        reader.beginArray()
                        while (reader.hasNext() && !isCancelled()) {
                            val msg = readGenericElement(reader)
                            index++
                            if (index > skipLines && !msg.isNullOrBlank()) onMessage(msg, index)
                        }
                        reader.endArray()
                    } else {
                        reader.skipValue()
                    }
                }
                reader.endObject()
                foundArray
            }
        }.getOrDefault(false)

        if (!parsedRoot && !isCancelled()) {
            // JSONL (one JSON object per line)
            var lineNo = 0L
            BufferedReader(InputStreamReader(BufferedInputStream(FileInputStream(file), 32 * 1024), charset), 32 * 1024).use { r ->
                while (!isCancelled()) {
                    val line = r.readLine() ?: break
                    lineNo++
                    if (lineNo <= skipLines || line.isBlank()) continue
                    val msg = runCatching {
                        org.json.JSONObject(line).let { obj ->
                            obj.optString("text").ifBlank {
                                obj.optString("message").ifBlank {
                                    obj.optString("body").ifBlank { obj.optString("content") }
                                }
                            }
                        }
                    }.getOrNull()
                    if (!msg.isNullOrBlank()) onMessage(msg, lineNo)
                }
            }
        }
    }

    private fun readGenericElement(reader: JsonReader): String? = when (reader.peek()) {
        JsonToken.STRING -> reader.nextString()
        JsonToken.BEGIN_OBJECT -> {
            var found: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "text", "message", "body", "content" -> {
                        val candidate = readFlexibleText(reader)
                        if (found.isNullOrBlank() && !candidate.isNullOrBlank()) found = candidate
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            found
        }
        else -> {
            reader.skipValue()
            null
        }
    }

    private fun readFirstNonWhitespace(file: File, charset: Charset): Char {
        openBomStrippedReader(file, charset, 1024).use { r ->
            while (true) {
                val c = r.read()
                if (c < 0) return '\u0000'
                val ch = c.toChar()
                if (!ch.isWhitespace() && ch != '\uFEFF') return ch
            }
        }
    }
}

class PlainTxtParser : ChatParser {
    override val id = "plain_txt"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean = true

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        val prefixRegex = Regex("""^(?:\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}(?::\d{2})?\s*[-:]?\s*)?(?:[^:\n]{1,30}:\s+)?""")
        var lineNo = 0L
        BufferedReader(InputStreamReader(BufferedInputStream(FileInputStream(file), 32 * 1024), charset), 32 * 1024).use { r ->
            while (!isCancelled()) {
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines || line.isBlank()) continue
                val stripped = prefixRegex.replace(line, "").trim()
                val msg = if (stripped.isNotEmpty()) stripped else line.trim()
                onMessage(msg, lineNo)
            }
        }
    }
}

private fun readFlexibleText(reader: JsonReader): String? = when (reader.peek()) {
    JsonToken.STRING -> reader.nextString()
    JsonToken.BEGIN_ARRAY -> {
        val sb = StringBuilder()
        reader.beginArray()
        while (reader.hasNext()) {
            when (reader.peek()) {
                JsonToken.STRING -> sb.append(reader.nextString())
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    while (reader.hasNext()) {
                        if (reader.nextName() == "text" && reader.peek() == JsonToken.STRING) {
                            sb.append(reader.nextString())
                        } else {
                            reader.skipValue()
                        }
                    }
                    reader.endObject()
                }
                else -> reader.skipValue()
            }
        }
        reader.endArray()
        sb.toString()
    }
    else -> {
        reader.skipValue()
        null
    }
}

private fun openBomStrippedReader(file: File, charset: Charset, bufferSize: Int): java.io.Reader {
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
