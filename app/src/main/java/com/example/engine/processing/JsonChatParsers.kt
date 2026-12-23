package com.example.engine.processing

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.nio.charset.Charset

/**
 * Telegram export parser. Supports both flat result.json (`messages` at the root) and the
 * full export layout (`chats.list[].messages`).
 */
class TelegramJsonParser : ChatParser {
    override val id = "telegram_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        val looksLikeMeta = joined.contains("\"sender_name\"") ||
            joined.contains("\"timestamp_ms\"") ||
            joined.contains("\"chat_messages\"") ||
            joined.contains("\"mapping\"")
        if (looksLikeMeta) return false
        val hasTelegramMessageFields =
            joined.contains("\"from_id\"") ||
                joined.contains("\"date_unixtime\"") ||
                joined.contains("\"text_entities\"") ||
                Regex(""""from"\s*:""").containsMatchIn(joined) ||
                Regex(""""date"\s*:""").containsMatchIn(joined) ||
                Regex(""""type"\s*:\s*"message"""").containsMatchIn(joined) ||
                Regex(""""type"\s*:\s*"service"""").containsMatchIn(joined)
        val hasMessages = joined.contains("\"messages\"")
        val hasFullExportShape = joined.contains("\"chats\"") && joined.contains("\"list\"") && hasMessages
        return (hasMessages && hasTelegramMessageFields) || hasFullExportShape
    }

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        var index = 0L
        fun emit(message: String?) {
            index++
            if (index > skipLines && !message.isNullOrBlank()) {
                onMessage(repairMojibake(message), index)
            }
        }
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return
            reader.beginObject()
            while (reader.hasNext() && !isCancelled()) {
                when (reader.nextName()) {
                    "messages" -> readMessagesArray(reader, isCancelled) { emit(it) }
                    "chats" -> readChats(reader, isCancelled) { emit(it) }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
        }
    }

    private fun readMessagesArray(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_ARRAY) {
            reader.skipValue()
            return
        }
        reader.beginArray()
        while (reader.hasNext() && !isCancelled()) {
            emit(readTelegramMessage(reader))
        }
        reader.endArray()
    }

    private fun readChats(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "list" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                reader.beginArray()
                while (reader.hasNext() && !isCancelled()) {
                    readChatObject(reader, isCancelled, emit)
                }
                reader.endArray()
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readChatObject(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "messages" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                reader.beginArray()
                while (reader.hasNext() && !isCancelled()) {
                    emit(readTelegramMessage(reader))
                }
                reader.endArray()
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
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
                "type" -> type = if (reader.peek() == JsonToken.STRING) reader.nextString() else {
                    reader.skipValue()
                    null
                }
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

    private val recognizedKeys = listOf("text", "message", "body", "content")

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        val hasKnownField = recognizedKeys.any { joined.contains("\"$it\"") }
        if (!hasKnownField) return false
        val trimmed = joined.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
        if (trimmed.startsWith("[")) return true
        if (joined.contains("\"messages\"") || joined.contains("\"data\"") || joined.contains("\"items\"")) return true
        return sampleLines.count { it.trimStart().startsWith("{") } >= 2
    }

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
                    if (index > skipLines && !msg.isNullOrBlank()) onMessage(repairMojibake(msg), index)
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
                    if ((name == "messages" || name == "data" || name == "items") &&
                        reader.peek() == JsonToken.BEGIN_ARRAY
                    ) {
                        foundArray = true
                        reader.beginArray()
                        while (reader.hasNext() && !isCancelled()) {
                            val msg = readGenericElement(reader)
                            index++
                            if (index > skipLines && !msg.isNullOrBlank()) onMessage(repairMojibake(msg), index)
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
            openBomStrippedReader(file, charset, 32 * 1024).use { r ->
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
                    if (!msg.isNullOrBlank()) onMessage(repairMojibake(msg), lineNo)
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

/**
 * Fallback for JSON layouts no parser recognizes. Importer skips these with an explicit reason
 * instead of storing a 0-message file as a guessed generic format.
 */
class UnknownJsonParser : ChatParser {
    override val id = "unknown_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean =
        fileName.lowercase().endsWith(".json")

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) {
        // Intentionally emits nothing; kept so legacy rows surface as a 0-message warning.
    }
}
