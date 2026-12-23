package com.example.engine.processing

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.nio.charset.Charset

/**
 * Instagram / Messenger export: root object (or array of threads) with a `messages` array
 * containing `{sender_name, timestamp_ms, content, type:"Generic"}` objects.
 */
class InstagramJsonParser : ChatParser {
    override val id = "instagram_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        val hasMessages = joined.contains("\"messages\"")
        val hasMetaFields = joined.contains("\"sender_name\"") || joined.contains("\"timestamp_ms\"")
        return hasMessages && hasMetaFields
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
            if (message.isNullOrBlank()) return
            index++
            if (index > skipLines) onMessage(repairMojibake(message), index)
        }
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.BEGIN_OBJECT -> readThread(reader, isCancelled) { emit(it) }
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext() && !isCancelled()) {
                        readThread(reader, isCancelled) { emit(it) }
                    }
                    reader.endArray()
                }
                else -> reader.skipValue()
            }
        }
    }

    private fun readThread(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "messages" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                reader.beginArray()
                while (reader.hasNext() && !isCancelled()) {
                    emit(readMessage(reader))
                }
                reader.endArray()
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readMessage(reader: JsonReader): String? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var content: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "content" -> {
                    val value = readFlexibleText(reader)
                    if (content.isNullOrBlank()) content = value
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return content
    }
}

/**
 * ChatGPT conversations.json: array of conversations with `mapping` nodes whose
 * `message.content.parts` holds text parts.
 */
class ChatGptJsonParser : ChatParser {
    override val id = "chatgpt_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        val joined = sampleLines.joinToString("\n")
        return joined.contains("\"mapping\"") &&
            (joined.contains("\"parts\"") || joined.contains("\"content\""))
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
            if (message.isNullOrBlank()) return
            index++
            if (index > skipLines) onMessage(repairMojibake(message), index)
        }
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext() && !isCancelled()) {
                        readConversation(reader, isCancelled) { emit(it) }
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    while (reader.hasNext() && !isCancelled()) {
                        when (reader.nextName()) {
                            "mapping" -> readMapping(reader, isCancelled) { emit(it) }
                            "conversations" -> {
                                if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                    reader.beginArray()
                                    while (reader.hasNext() && !isCancelled()) {
                                        readConversation(reader, isCancelled) { emit(it) }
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
                else -> reader.skipValue()
            }
        }
    }

    private fun readConversation(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "mapping" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                readMapping(reader, isCancelled, emit)
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readMapping(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            reader.nextName()
            readMappingNode(reader, isCancelled, emit)
        }
        reader.endObject()
    }

    private fun readMappingNode(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "message" && reader.peek() == JsonToken.BEGIN_OBJECT) {
                readMessage(reader, emit)
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readMessage(reader: JsonReader, emit: (String?) -> Unit) {
        var text: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "content" -> {
                    val value = readContent(reader)
                    if (text.isNullOrBlank()) text = value
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        if (!text.isNullOrBlank()) emit(text)
    }

    private fun readContent(reader: JsonReader): String? {
        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
            var parts: String? = null
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "parts" -> {
                        val value = readFlexibleText(reader)
                        if (parts.isNullOrBlank()) parts = value
                    }
                    "text" -> {
                        val value = readFlexibleText(reader)
                        if (parts.isNullOrBlank()) parts = value
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            return parts
        }
        return readFlexibleText(reader)
    }
}

/**
 * Claude export: array of conversations with `chat_messages[].text`.
 */
class ClaudeJsonParser : ChatParser {
    override val id = "claude_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean {
        if (!fileName.lowercase().endsWith(".json")) return false
        return sampleLines.joinToString("\n").contains("\"chat_messages\"")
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
            if (message.isNullOrBlank()) return
            index++
            if (index > skipLines) onMessage(repairMojibake(message), index)
        }
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext() && !isCancelled()) {
                        readConversation(reader, isCancelled) { emit(it) }
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    reader.beginObject()
                    while (reader.hasNext() && !isCancelled()) {
                        when (reader.nextName()) {
                            "chat_messages" -> readChatMessages(reader, isCancelled) { emit(it) }
                            "conversations" -> {
                                if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                    reader.beginArray()
                                    while (reader.hasNext() && !isCancelled()) {
                                        readConversation(reader, isCancelled) { emit(it) }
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
                else -> reader.skipValue()
            }
        }
    }

    private fun readConversation(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return
        }
        reader.beginObject()
        while (reader.hasNext() && !isCancelled()) {
            if (reader.nextName() == "chat_messages" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                readChatMessages(reader, isCancelled, emit)
            } else {
                reader.skipValue()
            }
        }
        reader.endObject()
    }

    private fun readChatMessages(reader: JsonReader, isCancelled: () -> Boolean, emit: (String?) -> Unit) {
        reader.beginArray()
        while (reader.hasNext() && !isCancelled()) {
            emit(readMessage(reader))
        }
        reader.endArray()
    }

    private fun readMessage(reader: JsonReader): String? {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null
        }
        var text: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "text" -> {
                    val value = readFlexibleText(reader)
                    if (text.isNullOrBlank()) text = value
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return text
    }
}
