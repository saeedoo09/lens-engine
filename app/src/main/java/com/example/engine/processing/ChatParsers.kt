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

    fun parseWithSender(
        file: File,
        charset: Charset,
        skipLines: Long = 0L,
        isCancelled: () -> Boolean,
        onMessage: (sender: String?, message: String, cursorLine: Long) -> Unit
    ) = parse(file, charset, skipLines, isCancelled) { msg, line ->
        onMessage(null, msg, line)
    }
}

object ChatParserRegistry {
    private val customParsers: MutableList<ChatParser> = mutableListOf()
    private val whatsAppParser = WhatsAppTxtParser()
    private val instagramParser = InstagramMessengerJsonParser()
    private val telegramParser = TelegramJsonParser()
    private val chatGptParser = ChatGptJsonParser()
    private val claudeParser = ClaudeJsonParser()
    private val genericJsonParser = GenericJsonParser()
    private val unknownJsonParser = UnknownJsonParser()
    private val plainTxtParser = PlainTxtParser()

    fun register(parser: ChatParser) {
        customParsers.add(0, parser)
    }

    fun selectParser(file: File, charset: Charset): ChatParser {
        val sample = ArrayList<String>(64)
        openBomStrippedReader(file, charset, 16 * 1024).use { r ->
            var lines = 0
            while (lines < 64) {
                val line = r.readLine() ?: break
                sample += line
                lines++
            }
        }
        customParsers.firstOrNull { it.canParse(file.name, sample) }?.let { return it }

        if (file.name.lowercase().endsWith(".json")) {
            return when (JsonFormatDetector.detect(file, charset)) {
                JsonFormatDetector.Detected.INSTAGRAM -> instagramParser
                JsonFormatDetector.Detected.TELEGRAM -> telegramParser
                JsonFormatDetector.Detected.CHATGPT -> chatGptParser
                JsonFormatDetector.Detected.CLAUDE -> claudeParser
                JsonFormatDetector.Detected.GENERIC -> genericJsonParser
                JsonFormatDetector.Detected.UNKNOWN -> unknownJsonParser
            }
        }

        if (whatsAppParser.canParse(file.name, sample)) return whatsAppParser
        return plainTxtParser
    }
}

class WhatsAppTxtParser : ChatParser {
    override val id = "whatsapp_txt"

    // Normalized header (ASCII digits, ASCII comma, bidi marks stripped) for Android & iOS exports
    private val headerRegex = Regex(
        """^(?:\[\d{1,4}[./-]\d{1,2}[./-]\d{1,4},?\s+\d{1,2}:\d{2}(?::\d{2})?(?:\s*(?:[ap]\.?m\.?|ص|م|صباحا|صباحاً|مساء|مساءً))?\]\s+|\d{1,4}[./-]\d{1,2}[./-]\d{1,4},?\s+\d{1,2}:\d{2}(?::\d{2})?(?:\s*(?:[ap]\.?m\.?|ص|م|صباحا|صباحاً|مساء|مساءً))?\s*[-–]\s*)(.*)$""",
        RegexOption.IGNORE_CASE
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
        "الصورة غير مضمنة",
        "الفيديو غير مضمن",
        "الملف الصوتي غير مضمن",
        "الملصق غير مضمن",
        "المستند غير مضمن",
        "الرسائل والمكالمات مشفرة تمامًا بين الطرفين",
        "الرسائل والمكالمات مشفرة تماما بين الطرفين"
    )

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".txt")) return false
        return sampleLines.any { line ->
            val (norm, _) = normalizeForHeader(line)
            headerRegex.matches(norm) && (norm.contains(',') || norm.startsWith('['))
        }
    }

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) = parseWithSender(file, charset, skipLines, isCancelled) { _, msg, line -> onMessage(msg, line) }

    override fun parseWithSender(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (sender: String?, message: String, cursorLine: Long) -> Unit
    ) {
        var lineNo = 0L
        var lastConsumedLine = 0L
        var currentSender: String? = null
        val current = StringBuilder()
        fun emit() {
            if (current.isEmpty()) return
            val msg = current.toString().trim()
            val sender = currentSender
            current.setLength(0)
            currentSender = null
            val low = stripBidi(msg).lowercase().trim()
            if (msg.isNotEmpty() && systemNoise.none { low.contains(it) }) {
                onMessage(sender, msg, lastConsumedLine)
            }
        }

        openBomStrippedReader(file, charset, 32 * 1024).use { r ->
            while (true) {
                if (isCancelled()) return
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines) continue
                val (norm, origMap) = normalizeForHeader(line)
                val m = headerRegex.matchEntire(norm)
                if (m != null) {
                    emit()
                    val bodyGroup = m.groups[1]
                    val origBody = if (bodyGroup != null && bodyGroup.range.first <= norm.length) {
                        line.substring(origMap[bodyGroup.range.first])
                    } else {
                        ""
                    }
                    val colonIdx = origBody.indexOf(": ")
                    if (colonIdx >= 0) {
                        val senderClean = stripBidi(origBody.substring(0, colonIdx)).trim().ifBlank { null }
                        currentSender = senderClean
                        current.append(origBody.substring(colonIdx + 2))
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

    private fun isBidiOrBom(c: Char): Boolean =
        c == '\u200E' || c == '\u200F' || c == '\u061C' ||
            c == '\uFEFF' || c in '\u202A'..'\u202E' || c in '\u2066'..'\u2069'

    private fun stripBidi(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) if (!isBidiOrBom(c)) sb.append(c)
        return sb.toString()
    }

    private fun normalizeForHeader(line: String): Pair<String, IntArray> {
        val sb = StringBuilder(line.length)
        val map = IntArray(line.length + 1)
        for (i in line.indices) {
            val c = line[i]
            if (isBidiOrBom(c)) continue
            val out = when (c) {
                in '\u0660'..'\u0669' -> ('0' + (c - '\u0660'))
                in '\u06F0'..'\u06F9' -> ('0' + (c - '\u06F0'))
                '،' -> ','
                '\u00A0', '\u202F' -> ' '
                else -> c
            }
            map[sb.length] = i
            sb.append(out)
        }
        map[sb.length] = line.length
        return sb.toString() to map
    }
}

/**
 * Supports both single-chat Telegram JSON (`messages[]`) and full account exports
 * (`chats.list[].messages[]` and `left_chats.list[].messages[]`).
 */
class TelegramJsonParser : ChatParser {
    override val id = "telegram_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        return joined.contains("\"messages\"") && !joined.contains("\"sender_name\"") &&
            !joined.contains("\"timestamp_ms\"") && (joined.contains("\"from\"") || joined.contains("\"date\"") || joined.contains("\"chats\""))
    }

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) = parseWithSender(file, charset, skipLines, isCancelled) { _, msg, line -> onMessage(msg, line) }

    override fun parseWithSender(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (sender: String?, message: String, cursorLine: Long) -> Unit
    ) {
        var index = 0L
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return
            reader.beginObject()
            while (reader.hasNext() && !isCancelled()) {
                when (reader.nextName()) {
                    "messages" -> {
                        index = readMessagesArray(reader, index, skipLines, isCancelled, onMessage)
                    }
                    "chats", "left_chats" -> {
                        index = readChatsContainer(reader, index, skipLines, isCancelled, onMessage)
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
    }

    private fun readChatsContainer(
        reader: JsonReader,
        startIndex: Long,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String?, String, Long) -> Unit
    ): Long {
        var index = startIndex
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return index
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            when (reader.nextName()) {
                "list" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext() && !isCancelled()) {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                reader.beginObject()
                                while (reader.hasNext() && !isCancelled()) {
                                    when (reader.nextName()) {
                                        "messages" -> index = readMessagesArray(reader, index, skipLines, isCancelled, onMessage)
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                            } else {
                                reader.skipValue()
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
        return index
    }

    private fun readMessagesArray(
        reader: JsonReader,
        startIndex: Long,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String?, String, Long) -> Unit
    ): Long {
        var index = startIndex
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return index
        }
        reader.beginArray()
        while (reader.hasNext() && !isCancelled()) {
            val (sender, msg) = readTelegramMessage(reader)
            index++
            if (index > skipLines && !msg.isNullOrBlank()) {
                onMessage(sender, msg, index)
            }
        }
        reader.endArray()
        return index
    }

    private fun readTelegramMessage(reader: JsonReader): Pair<String?, String?> {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var type: String? = null
        var text: String? = null
        var from: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> type = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                "from" -> from = if (reader.peek() == JsonToken.STRING) reader.nextString().trim().ifBlank { null } else { reader.skipValue(); null }
                "text" -> text = readFlexibleText(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return if (type == null || type == "message") from to text else null to null
    }
}

class GenericJsonParser : ChatParser {
    override val id = "generic_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean = false

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) = parseWithSender(file, charset, skipLines, isCancelled) { _, msg, line -> onMessage(msg, line) }

    override fun parseWithSender(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (sender: String?, message: String, cursorLine: Long) -> Unit
    ) {
        var index = 0L
        val firstNonWs = readFirstNonWhitespace(file, charset)
        if (firstNonWs == '[') {
            JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
                reader.isLenient = true
                reader.beginArray()
                while (reader.hasNext() && !isCancelled()) {
                    val (sender, msg) = readGenericElement(reader)
                    index++
                    if (index > skipLines && !msg.isNullOrBlank()) onMessage(sender, msg, index)
                }
                reader.endArray()
            }
            return
        }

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
                            val (sender, msg) = readGenericElement(reader)
                            index++
                            if (index > skipLines && !msg.isNullOrBlank()) onMessage(sender, msg, index)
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
            var lineNo = 0L
            openBomStrippedReader(file, charset, 32 * 1024).use { r ->
                while (!isCancelled()) {
                    val line = r.readLine() ?: break
                    lineNo++
                    if (lineNo <= skipLines || line.isBlank()) continue
                    val parsed = runCatching {
                        org.json.JSONObject(line).let { obj ->
                            val msg = obj.optString("text").ifBlank {
                                obj.optString("message").ifBlank {
                                    obj.optString("body").ifBlank { obj.optString("content") }
                                }
                            }
                            val sender = obj.optString("sender").ifBlank {
                                obj.optString("from").ifBlank { obj.optString("author") }
                            }.ifBlank { null }
                            sender to msg
                        }
                    }.getOrNull()
                    if (parsed != null && parsed.second.isNotBlank()) onMessage(parsed.first, parsed.second, lineNo)
                }
            }
        }
    }

    private fun readGenericElement(reader: JsonReader): Pair<String?, String?> = when (reader.peek()) {
        JsonToken.STRING -> null to reader.nextString()
        JsonToken.BEGIN_OBJECT -> {
            var found: String? = null
            var sender: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "text", "message", "body", "content" -> {
                        val candidate = readFlexibleText(reader)
                        if (found.isNullOrBlank() && !candidate.isNullOrBlank()) found = candidate
                    }
                    "sender", "from", "author" -> {
                        if (reader.peek() == JsonToken.STRING) {
                            sender = reader.nextString().trim().ifBlank { null }
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            sender to found
        }
        else -> {
            reader.skipValue()
            null to null
        }
    }
}

class PlainTxtParser : ChatParser {
    override val id = "plain_txt"

    private val isoTimestampSenderRegex = Regex(
        """^\d{4}-\d{2}-\d{2}[T\s]\d{2}:\d{2}(?::\d{2})?\s*[-–:]\s*(?:([\p{L}][\p{L}\p{M}0-9 ._\-]{0,29}):\s+)?(.*)$"""
    )
    private val senderOnlyRegex = Regex("""^([\p{L}][\p{L}\p{M}0-9 ._\-]{0,29}):\s+(\S.*)$""")

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean = true

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) = parseWithSender(file, charset, skipLines, isCancelled) { _, msg, line -> onMessage(msg, line) }

    override fun parseWithSender(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (sender: String?, message: String, cursorLine: Long) -> Unit
    ) {
        val stripSenderPrefix = detectHasSenderPrefixes(file, charset)
        var lineNo = 0L
        openBomStrippedReader(file, charset, 32 * 1024).use { r ->
            while (!isCancelled()) {
                val line = r.readLine() ?: break
                lineNo++
                if (lineNo <= skipLines || line.isBlank()) continue
                val tsMatch = isoTimestampSenderRegex.matchEntire(line)
                if (tsMatch != null) {
                    val sender = tsMatch.groupValues[1].trim().ifBlank { null }
                    val msg = tsMatch.groupValues[2].trim()
                    if (msg.isNotEmpty()) onMessage(sender, msg, lineNo)
                    continue
                }
                if (stripSenderPrefix) {
                    val sm = senderOnlyRegex.matchEntire(line)
                    if (sm != null) {
                        val sender = sm.groupValues[1].trim().ifBlank { null }
                        val msg = sm.groupValues[2].trim()
                        if (msg.isNotEmpty()) onMessage(sender, msg, lineNo)
                        continue
                    }
                }
                val msg = line.trim()
                if (msg.isNotEmpty()) onMessage(null, msg, lineNo)
            }
        }
    }

    /**
     * Only strip "Name: " prefixes when the file clearly looks like a chat log with recurring
     * short sender names (>= 3 matches, >= 60% of sampled non-empty lines, and repeated senders).
     */
    private fun detectHasSenderPrefixes(file: File, charset: Charset): Boolean {
        var total = 0
        var matched = 0
        val counts = HashMap<String, Int>()
        openBomStrippedReader(file, charset, 16 * 1024).use { r ->
            while (total < 200) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                total++
                val m = senderOnlyRegex.matchEntire(line) ?: continue
                val prefix = m.groupValues[1].trim()
                if (prefix.split(' ').size <= 3) {
                    matched++
                    val k = prefix.lowercase()
                    counts[k] = (counts[k] ?: 0) + 1
                }
            }
        }
        if (matched < 3) return false
        if (matched * 10 < total * 6) return false
        val hasRepeat = counts.values.any { it >= 2 }
        return hasRepeat || (matched >= 4 && counts.size <= 3)
    }
}

internal fun readFlexibleText(reader: JsonReader): String? = when (reader.peek()) {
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

internal fun readFirstNonWhitespace(file: File, charset: Charset): Char {
    openBomStrippedReader(file, charset, 1024).use { r ->
        while (true) {
            val c = r.read()
            if (c < 0) return '\u0000'
            val ch = c.toChar()
            if (!ch.isWhitespace() && ch != '\uFEFF') return ch
        }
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
