package com.example.engine.processing

import android.util.JsonReader
import android.util.JsonToken
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/**
 * Decodes Meta (Instagram / Messenger) UTF-8-as-Latin-1 mojibake escapes safely.
 * Leaves already-valid Unicode (e.g. Arabic/emoji) and genuine Latin-1 text (e.g. "café") intact.
 */
internal fun decodeMetaMojibake(input: String): String {
    if (input.isEmpty()) return input
    val hasNonAscii = input.any { it.code >= 0x80 }
    if (!hasNonAscii) return input
    val allLatin1 = input.all { it.code <= 0xFF }
    val bytes = if (allLatin1) {
        ByteArray(input.length) { input[it].code.toByte() }
    } else {
        // Handle UTF-8 bytes mis-decoded through Windows-1252 (e.g. Arabic 'م' -> 0xD9 0x85 -> "Ù…")
        val cp1252 = Charset.forName("windows-1252")
        val encoder = cp1252.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        try {
            val bb = encoder.encode(java.nio.CharBuffer.wrap(input))
            ByteArray(bb.remaining()).also { bb.get(it) }
        } catch (_: CharacterCodingException) {
            return input
        }
    }
    return try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        input
    }
}

/**
 * Streaming, O(1)-memory JSON structure probe so minified single-line exports
 * (Telegram full export, Instagram/Messenger, ChatGPT, Claude) are detected accurately
 * without guessing unknown JSON layouts silently.
 */
internal object JsonFormatDetector {
    enum class Detected {
        INSTAGRAM,
        TELEGRAM,
        CHATGPT,
        CLAUDE,
        GENERIC,
        UNKNOWN
    }

    private val GENERIC_TEXT_KEYS = setOf("text", "message", "body", "content")

    fun detect(file: File, charset: Charset): Detected {
        val firstNonWs = readFirstNonWhitespace(file, charset)
        if (firstNonWs == '[') {
            return detectArray(file, charset)
        }
        if (firstNonWs == '{') {
            val objDetected = detectObject(file, charset)
            if (objDetected != Detected.UNKNOWN) return objDetected
            return detectJsonl(file, charset)
        }
        return Detected.UNKNOWN
    }

    private fun detectArray(file: File, charset: Charset): Detected = runCatching {
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            reader.beginArray()
            var checked = 0
            while (reader.hasNext() && checked < 10) {
                checked++
                when (reader.peek()) {
                    JsonToken.STRING -> return@use Detected.GENERIC
                    JsonToken.BEGIN_OBJECT -> {
                        var hasMapping = false
                        var hasChatMessages = false
                        var hasGenericText = false
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "mapping" -> {
                                    hasMapping = reader.peek() == JsonToken.BEGIN_OBJECT
                                    reader.skipValue()
                                }
                                "chat_messages" -> {
                                    hasChatMessages = reader.peek() == JsonToken.BEGIN_ARRAY
                                    reader.skipValue()
                                }
                                in GENERIC_TEXT_KEYS -> {
                                    val tok = reader.peek()
                                    if (tok == JsonToken.STRING || tok == JsonToken.BEGIN_ARRAY) hasGenericText = true
                                    reader.skipValue()
                                }
                                else -> reader.skipValue()
                            }
                        }
                        reader.endObject()
                        if (hasMapping) return@use Detected.CHATGPT
                        if (hasChatMessages) return@use Detected.CLAUDE
                        if (hasGenericText) return@use Detected.GENERIC
                    }
                    else -> reader.skipValue()
                }
            }
            Detected.UNKNOWN
        }
    }.getOrDefault(Detected.UNKNOWN)

    private fun detectObject(file: File, charset: Charset): Detected = runCatching {
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            if (reader.peek() != JsonToken.BEGIN_OBJECT) return@use Detected.UNKNOWN
            reader.beginObject()

            var hasParticipants = false
            var hasIsStillParticipant = false
            var hasThreadPath = false
            var hasMapping = false
            var hasChatMessages = false
            var hasChatsListWithMessages = false
            var hasRootMessages = false
            var rootMsgLooksMeta = false
            var rootMsgLooksTelegram = false
            var hasGenericWrappedArray = false

            while (reader.hasNext()) {
                val key = reader.nextName()
                when (key) {
                    "participants" -> {
                        hasParticipants = reader.peek() == JsonToken.BEGIN_ARRAY
                        reader.skipValue()
                    }
                    "is_still_participant" -> {
                        hasIsStillParticipant = true
                        reader.skipValue()
                    }
                    "thread_path" -> {
                        hasThreadPath = true
                        reader.skipValue()
                    }
                    "mapping" -> {
                        hasMapping = reader.peek() == JsonToken.BEGIN_OBJECT
                        reader.skipValue()
                    }
                    "chat_messages" -> {
                        hasChatMessages = reader.peek() == JsonToken.BEGIN_ARRAY
                        reader.skipValue()
                    }
                    "chats", "left_chats" -> {
                        if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                            if (probeTelegramChatsContainer(reader)) {
                                hasChatsListWithMessages = true
                            }
                        } else {
                            reader.skipValue()
                        }
                    }
                    "messages" -> {
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            hasRootMessages = true
                            val msgProbe = probeMessagesArray(reader)
                            rootMsgLooksMeta = msgProbe.looksMeta
                            rootMsgLooksTelegram = msgProbe.looksTelegram
                            if (msgProbe.hasGenericText) hasGenericWrappedArray = true
                        } else {
                            reader.skipValue()
                        }
                    }
                    "data", "items" -> {
                        if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                            val probe = probeMessagesArray(reader)
                            if (probe.hasGenericText || probe.hasStringElements) hasGenericWrappedArray = true
                        } else {
                            reader.skipValue()
                        }
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()

            when {
                hasChatsListWithMessages -> Detected.TELEGRAM
                hasRootMessages && (hasParticipants || hasIsStillParticipant || hasThreadPath || rootMsgLooksMeta) -> Detected.INSTAGRAM
                hasRootMessages && rootMsgLooksTelegram -> Detected.TELEGRAM
                hasMapping -> Detected.CHATGPT
                hasChatMessages -> Detected.CLAUDE
                hasGenericWrappedArray -> Detected.GENERIC
                else -> Detected.UNKNOWN
            }
        }
    }.getOrDefault(Detected.UNKNOWN)

    private fun probeTelegramChatsContainer(reader: JsonReader): Boolean {
        var found = false
        reader.beginObject()
        while (reader.hasNext()) {
            val k = reader.nextName()
            if (k == "list" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                reader.beginArray()
                var checked = 0
                while (reader.hasNext()) {
                    if (checked < 5 && reader.peek() == JsonToken.BEGIN_OBJECT) {
                        checked++
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "messages" && reader.peek() == JsonToken.BEGIN_ARRAY) {
                                found = true
                            }
                            reader.skipValue()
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
        reader.endObject()
        return found
    }

    private data class MessagesProbe(
        val looksMeta: Boolean,
        val looksTelegram: Boolean,
        val hasGenericText: Boolean,
        val hasStringElements: Boolean
    )

    private fun probeMessagesArray(reader: JsonReader): MessagesProbe {
        var looksMeta = false
        var looksTelegram = false
        var hasGenericText = false
        var hasStringElements = false
        reader.beginArray()
        var checked = 0
        while (reader.hasNext()) {
            if (checked >= 15) {
                reader.skipValue()
                continue
            }
            checked++
            when (reader.peek()) {
                JsonToken.STRING -> {
                    hasStringElements = true
                    reader.skipValue()
                }
                JsonToken.BEGIN_OBJECT -> {
                    var msgType: String? = null
                    var hasContent = false
                    var hasText = false
                    var hasSenderName = false
                    var hasTimestampMs = false
                    var hasFrom = false
                    var hasDate = false
                    var hasId = false
                    reader.beginObject()
                    while (reader.hasNext()) {
                        when (reader.nextName()) {
                            "sender_name" -> { hasSenderName = true; reader.skipValue() }
                            "timestamp_ms" -> { hasTimestampMs = true; reader.skipValue() }
                            "content" -> { hasContent = true; hasGenericText = true; reader.skipValue() }
                            "text" -> { hasText = true; hasGenericText = true; reader.skipValue() }
                            "message", "body" -> { hasGenericText = true; reader.skipValue() }
                            "from" -> { hasFrom = true; reader.skipValue() }
                            "date" -> { hasDate = true; reader.skipValue() }
                            "id" -> { hasId = true; reader.skipValue() }
                            "type" -> {
                                msgType = if (reader.peek() == JsonToken.STRING) reader.nextString() else {
                                    reader.skipValue(); null
                                }
                            }
                            else -> reader.skipValue()
                        }
                    }
                    reader.endObject()
                    if (hasSenderName || hasTimestampMs || msgType.equals("Generic", ignoreCase = true) ||
                        (hasContent && !hasText)
                    ) {
                        looksMeta = true
                    }
                    if (!looksMeta && (hasFrom || hasText || msgType == "message" || msgType == "service") &&
                        (hasFrom || hasDate || hasId)
                    ) {
                        looksTelegram = true
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endArray()
        return MessagesProbe(looksMeta, looksTelegram, hasGenericText, hasStringElements)
    }

    private fun detectJsonl(file: File, charset: Charset): Detected {
        var jsonObjects = 0
        var textHits = 0
        openBomStrippedReader(file, charset, 16 * 1024).use { r ->
            var lines = 0
            while (lines < 20) {
                val line = r.readLine() ?: break
                if (line.isBlank()) continue
                lines++
                val trimmed = line.trim()
                if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return Detected.UNKNOWN
                val ok = runCatching {
                    val obj = org.json.JSONObject(trimmed)
                    jsonObjects++
                    if (GENERIC_TEXT_KEYS.any { obj.has(it) && obj.opt(it) is String }) textHits++
                    true
                }.getOrDefault(false)
                if (!ok) return Detected.UNKNOWN
            }
        }
        return if (jsonObjects > 0 && textHits > 0) Detected.GENERIC else Detected.UNKNOWN
    }
}

/**
 * Instagram and Facebook Messenger JSON export parser:
 * `{ participants: [...], messages: [{ sender_name, timestamp_ms, content, type: "Generic" }] }`
 * Decodes Meta's UTF-8-as-Latin-1 mojibake escapes for both sender names and message text.
 */
class InstagramMessengerJsonParser : ChatParser {
    override val id = "instagram_json"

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
                                val (sender, content) = readMetaMessage(reader)
                                index++
                                if (index > skipLines && !content.isNullOrBlank()) {
                                    onMessage(sender, content, index)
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

    private fun readMetaMessage(reader: JsonReader): Pair<String?, String?> {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var type: String? = null
        var content: String? = null
        var sender: String? = null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "type" -> type = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                "content" -> content = if (reader.peek() == JsonToken.STRING) decodeMetaMojibake(reader.nextString()) else { reader.skipValue(); null }
                "sender_name" -> sender = if (reader.peek() == JsonToken.STRING) decodeMetaMojibake(reader.nextString()).trim().ifBlank { null } else { reader.skipValue(); null }
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        val allowedType = type == null || type.equals("Generic", ignoreCase = true)
        return if (allowedType) sender to content else null to null
    }
}

/**
 * ChatGPT `conversations.json` parser (`mapping -> node.message.content.parts`).
 * Keeps user messages (role == "user" or missing) and skips system/tool/assistant boilerplate.
 */
class ChatGptJsonParser : ChatParser {
    override val id = "chatgpt_json"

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
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext() && !isCancelled()) {
                        index = readConversation(reader, index, skipLines, isCancelled, onMessage)
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    readConversation(reader, index, skipLines, isCancelled, onMessage)
                }
                else -> Unit
            }
        }
    }

    private fun readConversation(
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
                "mapping" -> {
                    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext() && !isCancelled()) {
                            reader.nextName() // node id
                            val (sender, text) = readNode(reader)
                            index++
                            if (index > skipLines && !text.isNullOrBlank()) {
                                onMessage(sender, text, index)
                            }
                        }
                        reader.endObject()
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

    private fun readNode(reader: JsonReader): Pair<String?, String?> {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var result: Pair<String?, String?> = null to null
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "message" -> result = readMessage(reader)
                else -> reader.skipValue()
            }
        }
        reader.endObject()
        return result
    }

    private fun readMessage(reader: JsonReader): Pair<String?, String?> {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var role: String? = null
        var contentType: String? = null
        val partsBuf = StringBuilder()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "author" -> {
                    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            if (reader.nextName() == "role" && reader.peek() == JsonToken.STRING) {
                                role = reader.nextString()
                            } else {
                                reader.skipValue()
                            }
                        }
                        reader.endObject()
                    } else {
                        reader.skipValue()
                    }
                }
                "content" -> {
                    if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                        reader.beginObject()
                        while (reader.hasNext()) {
                            when (reader.nextName()) {
                                "content_type" -> {
                                    contentType = if (reader.peek() == JsonToken.STRING) reader.nextString() else {
                                        reader.skipValue(); null
                                    }
                                }
                                "parts" -> {
                                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                                        reader.beginArray()
                                        while (reader.hasNext()) {
                                            if (reader.peek() == JsonToken.STRING) {
                                                val p = reader.nextString()
                                                if (p.isNotBlank()) {
                                                    if (partsBuf.isNotEmpty() && !partsBuf.last().isWhitespace() && !p.first().isWhitespace()) {
                                                        partsBuf.append('\n')
                                                    }
                                                    partsBuf.append(p)
                                                }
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
                    } else {
                        reader.skipValue()
                    }
                }
                else -> reader.skipValue()
            }
        }
        reader.endObject()

        val allowedRole = role == null || role == "user"
        val allowedType = contentType == null || contentType == "text" || contentType == "multimodal_text"
        val text = partsBuf.toString().trim()
        return if (allowedRole && allowedType && text.isNotEmpty()) {
            (role ?: "user") to text
        } else {
            null to null
        }
    }
}

/**
 * Claude export parser (`chat_messages[].text` and fallback `content[].text` for type "text").
 * Keeps human messages (sender == "human" or missing) and skips assistant/thinking/tool blocks.
 */
class ClaudeJsonParser : ChatParser {
    override val id = "claude_json"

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
        JsonReader(openBomStrippedReader(file, charset, 32 * 1024)).use { reader ->
            reader.isLenient = true
            when (reader.peek()) {
                JsonToken.BEGIN_ARRAY -> {
                    reader.beginArray()
                    while (reader.hasNext() && !isCancelled()) {
                        index = readConversation(reader, index, skipLines, isCancelled, onMessage)
                    }
                    reader.endArray()
                }
                JsonToken.BEGIN_OBJECT -> {
                    readConversation(reader, index, skipLines, isCancelled, onMessage)
                }
                else -> Unit
            }
        }
    }

    private fun readConversation(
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
                "chat_messages" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext() && !isCancelled()) {
                            val (sender, text) = readClaudeMessage(reader)
                            index++
                            if (index > skipLines && !text.isNullOrBlank()) {
                                onMessage(sender, text, index)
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

    private fun readClaudeMessage(reader: JsonReader): Pair<String?, String?> {
        if (reader.peek() != JsonToken.BEGIN_OBJECT) {
            reader.skipValue()
            return null to null
        }
        var sender: String? = null
        var text: String? = null
        val contentBuf = StringBuilder()
        reader.beginObject()
        while (reader.hasNext()) {
            when (reader.nextName()) {
                "sender" -> sender = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                "text" -> text = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                "content" -> {
                    if (reader.peek() == JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) {
                            if (reader.peek() == JsonToken.BEGIN_OBJECT) {
                                var blockType: String? = null
                                var blockText: String? = null
                                reader.beginObject()
                                while (reader.hasNext()) {
                                    when (reader.nextName()) {
                                        "type" -> blockType = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                                        "text" -> blockText = if (reader.peek() == JsonToken.STRING) reader.nextString() else { reader.skipValue(); null }
                                        else -> reader.skipValue()
                                    }
                                }
                                reader.endObject()
                                if ((blockType == null || blockType == "text") && !blockText.isNullOrBlank()) {
                                    if (contentBuf.isNotEmpty()) contentBuf.append('\n')
                                    contentBuf.append(blockText)
                                }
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
        val allowedSender = sender == null || sender.equals("human", ignoreCase = true)
        val finalText = text?.trim()?.takeIf { it.isNotEmpty() } ?: contentBuf.toString().trim()
        return if (allowedSender && finalText.isNotEmpty()) (sender ?: "human") to finalText else null to null
    }
}

/** Explicit marker parser for unrecognized JSON layouts so they are NEVER silently guessed or treated as plain text. */
class UnknownJsonParser : ChatParser {
    override val id = "unknown_json"

    override fun canParse(fileName: String, sampleLines: List<String>): Boolean = false

    override fun parse(
        file: File,
        charset: Charset,
        skipLines: Long,
        isCancelled: () -> Boolean,
        onMessage: (String, Long) -> Unit
    ) = Unit
}
