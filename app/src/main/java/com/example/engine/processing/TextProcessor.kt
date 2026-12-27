package com.example.engine.processing

import com.example.engine.lens.Norm
import java.security.MessageDigest

/**
 * Cleans chat messages, detects language, filters invalid tokens matching Dictionary.kt limits,
 * computes deterministic dedup hashes and 5% holdout splits, and extracts normalized n-grams.
 */
object TextProcessor {
    const val MAX_WORD_LEN = 40
    const val START_MARKER = "^"

    data class Options(
        val cleanText: Boolean = true,
        val removeEmpty: Boolean = true,
        val removeDuplicates: Boolean = true,
        val keepDiacritics: Boolean = true
    )

    data class ProcessedMessage(
        val lang: String,
        val dedupHash: Long,
        val isHoldout: Boolean,
        val words: List<String>,
        val bigrams: List<Pair<String, String>>,
        val trigrams: List<Triple<String, String, String>>
    )

    private val URL_REGEX = Regex("""(?i)\b(?:https?://|www\.)\S+|\b[a-z0-9-]+\.(?:com|net|org|io|eg|me|co|edu|gov|app|ly|tk|xyz)(?:/\S*)?""")
    private val BANNED_URL_TOKENS = setOf("http", "https", "www")
    private val EMAIL_REGEX = Regex("""(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}""")
    private val PHONE_REGEX = Regex("""\+?\d[\d\s\-().]{6,}\d""")
    private val INVISIBLE_REGEX = Regex("""[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF]""")
    private val SPACE_REGEX = Regex("""\s+""")
    private val SENTENCE_SPLIT_REGEX = Regex("""[.!?؟\n\r]+""")

    private val HTML_ENTITY_REGEX = Regex("""&(?:#(\d+)|#[xX]([0-9a-fA-F]+)|([a-zA-Z][a-zA-Z0-9]{1,31}));""")
    private val HTML_ENTITY_ARTIFACT_REGEX = Regex("""(?i)(?:&(?:quot|apos|amp|lt|gt|nbsp|#39|#x27|#x2f|#x3a|#x2e|#\d+);|(?:^|\t)(?:quot|apos|amp|#39)(?:\t|$))""")
    private val ENTITY_TOKEN_SET = setOf("quot", "apos", "amp", "#39")

    private val NAMED_ENTITIES = mapOf(
        "quot" to "\"",
        "apos" to "'",
        "amp" to "&",
        "lt" to "<",
        "gt" to ">",
        "nbsp" to " ",
        "ensp" to " ",
        "emsp" to " ",
        "thinsp" to " ",
        "ndash" to "\u2013",
        "mdash" to "\u2014",
        "hellip" to "\u2026",
        "lsquo" to "\u2018",
        "rsquo" to "\u2019",
        "ldquo" to "\u201C",
        "rdquo" to "\u201D",
        "laquo" to "\u00AB",
        "raquo" to "\u00BB",
        "copy" to "\u00A9",
        "reg" to "\u00AE",
        "trade" to "\u2122",
        "zwnj" to "\u200C",
        "zwj" to "\u200D",
        "lrm" to "\u200E",
        "rlm" to "\u200F"
    )

    /**
     * Decodes HTML entities (named, numeric decimal/hex and double-encoded forms such as
     * `&amp;quot;`) before any URL/tokenization work so words like `quot`, `apos`, `amp`
     * or `#39` never reach the trainer.
     */
    fun decodeHtmlEntities(raw: String): String {
        if (raw.isEmpty() || !raw.contains('&')) return raw
        var current = raw
        repeat(8) {
            var changed = false
            val next = HTML_ENTITY_REGEX.replace(current) { match ->
                val decimal = match.groupValues[1]
                val hex = match.groupValues[2]
                val named = match.groupValues[3]
                val replacement: String? = when {
                    decimal.isNotEmpty() -> decodeCodePoint(decimal.toIntOrNull())
                    hex.isNotEmpty() -> decodeCodePoint(hex.toIntOrNull(16))
                    named.isNotEmpty() -> NAMED_ENTITIES[named.lowercase()]
                    else -> null
                }
                if (replacement != null) {
                    changed = true
                    replacement
                } else {
                    match.value
                }
            }
            current = next
            if (!changed) return current
        }
        return current
    }

    private fun decodeCodePoint(code: Int?): String? {
        if (code == null || code <= 0 || code > 0x10FFFF) return null
        if (code in 0xD800..0xDFFF) return null
        // Allow tab/newline as separators; drop other C0/C1 control entity references.
        if (code < 0x20 && code != '\t'.code && code != '\n'.code) return null
        return String(Character.toChars(code))
    }

    fun isHtmlEntityArtifactToken(token: String): Boolean {
        val low = token.lowercase()
        if (low in ENTITY_TOKEN_SET) return true
        if (low.startsWith("&") && low.endsWith(";")) return true
        return low.contains("&quot;") || low.contains("&apos;") || low.contains("&amp;") || low.contains("&#39;")
    }

    /** Detects leftover HTML entity artifacts in a raw TSV line (including `&amp;quot;`). */
    fun containsHtmlEntityArtifact(line: String): Boolean {
        val decoded = decodeHtmlEntities(line)
        if (HTML_ENTITY_ARTIFACT_REGEX.containsMatchIn(line) || HTML_ENTITY_ARTIFACT_REGEX.containsMatchIn(decoded)) {
            return true
        }
        val tokens = line.split('\t').dropLast(1)
        return tokens.any { isHtmlEntityArtifactToken(it) }
    }

    /** True when the text has a link; used to drop link-spam messages completely. */
    fun containsLink(raw: String): Boolean = URL_REGEX.containsMatchIn(EMAIL_REGEX.replace(raw, " "))

    fun cleanMessage(raw: String, options: Options): String {
        var text = decodeHtmlEntities(raw).replace(INVISIBLE_REGEX, "")
        if (options.cleanText) {
            text = EMAIL_REGEX.replace(text, " ")
            text = URL_REGEX.replace(text, " ")
            text = PHONE_REGEX.replace(text, " ")
            // Drop ASCII/Unicode control chars except newline/space
            val sb = StringBuilder(text.length)
            for (c in text) {
                if (c == '\n' || c == ' ' || c == '\t' || !Character.isISOControl(c)) {
                    sb.append(c)
                }
            }
            text = sb.toString()
        }
        return text.trim().replace(SPACE_REGEX, " ")
    }

    /** Detects primary language ("ar" or "en") by letter count; returns null for non-letter text. */
    fun detectLang(text: String): String? {
        var ar = 0
        var lat = 0
        for (c in text) {
            when {
                isArabicLetter(c) -> ar++
                isLatinLetter(c) -> lat++
            }
        }
        if (ar == 0 && lat == 0) return null
        return if (ar >= lat) "ar" else "en"
    }

    fun isArabicLetter(c: Char): Boolean = c.isLetter() && (
        c in '\u0600'..'\u06FF' || c in '\u0750'..'\u077F' || c in '\u08A0'..'\u08FF' ||
            c in '\uFB50'..'\uFDFF' || c in '\uFE70'..'\uFEFF'
        )

    fun isArabicDiacriticOrTatweel(c: Char): Boolean =
        c in '\u064B'..'\u065F' || c == '\u0670' || c == '\u0640' || c in '\u06D6'..'\u06ED'

    fun isLatinLetter(c: Char): Boolean = c.isLetter() && (
        c in 'a'..'z' || c in 'A'..'Z' || c in '\u00C0'..'\u00D6' || c in '\u00D8'..'\u00F6' ||
            c in '\u00F8'..'\u024F' || c in '\u1E00'..'\u1EFF'
        )

    /**
     * True only when every letter/symbol in [word] belongs to the expected language script.
     * English allows internal apostrophes; Arabic allows diacritics/tatweel.
     */
    fun isWordInLangScript(lang: String, word: String): Boolean {
        if (word.isEmpty()) return false
        var hasLetter = false
        for (c in word) {
            if (lang == "ar") {
                when {
                    isArabicLetter(c) -> hasLetter = true
                    isArabicDiacriticOrTatweel(c) -> {}
                    else -> return false
                }
            } else {
                when {
                    isLatinLetter(c) -> hasLetter = true
                    c == '\'' || c == '\u2019' -> {}
                    else -> return false
                }
            }
        }
        return hasLetter
    }

    /** Returns true when [word] is a script-pure word that contains a foreign-script letter. */
    fun hasWrongScript(lang: String, word: String): Boolean {
        if (word.isEmpty() || word == START_MARKER) return false
        val hasLetter = word.any { it.isLetter() }
        if (!hasLetter) return false
        if (isWordInLangScript(lang, word)) return false
        // A token with non-script punctuation but otherwise correct script is handled by content safety.
        return if (lang == "ar") {
            word.any { isLatinLetter(it) || (it.isLetter() && !isArabicLetter(it)) }
        } else {
            word.any { it.isLetter() && !isLatinLetter(it) }
        }
    }

    fun isValidWord(word: String): Boolean {
        if (word.isEmpty() || word.length > MAX_WORD_LEN) return false
        if (word.lowercase(java.util.Locale.US) in BANNED_URL_TOKENS) return false
        var hasLetter = false
        for (c in word) {
            if (c.isDigit() || Character.isISOControl(c) || c == '\t' || c == '\n' || c == '\r' || c == '\u0001') {
                return false
            }
            if (c.isLetter()) hasLetter = true
        }
        return hasLetter
    }

    fun stripArabicDiacritics(s: String): String {
        val sb = StringBuilder(s.length)
        for (c in s) {
            if (c !in 'ً'..'ْ' && c !in '\u0653'..'\u0655' && c != '\u0670' && c != 'ـ') {
                sb.append(c)
            }
        }
        return sb.toString()
    }

    fun isSystemMessage(raw: String): Boolean = SystemMessageFilter.isSystemMessage(raw)

    fun process(raw: String, options: Options): ProcessedMessage? {
        val decoded = decodeHtmlEntities(raw)
        if (SystemMessageFilter.isSystemMessage(decoded)) return null
        if (options.cleanText && containsLink(decoded)) return null
        val cleaned = cleanMessage(decoded, options)
        if (options.removeEmpty && cleaned.isEmpty()) return null
        if (cleaned.isEmpty()) return null

        val lang = detectLang(cleaned) ?: return null
        val hash = hash64(Norm.of(lang, cleaned))
        // Deterministic 5% holdout split based on message hash
        val isHoldout = (hash and Long.MAX_VALUE) % 20L == 0L

        val words = ArrayList<String>()
        val bigrams = ArrayList<Pair<String, String>>()
        val trigrams = ArrayList<Triple<String, String, String>>()

        val segments = SENTENCE_SPLIT_REGEX.split(cleaned)
        for (seg in segments) {
            val tokens = tokenizeSegment(seg, lang, options.keepDiacritics)
            if (tokens.isEmpty()) continue
            var prev2: String? = null
            var prev: String? = null
            for (tok in tokens) {
                words += tok
                // Context keys are ALWAYS normalized (diacritics stripped) to match Dictionary.kt nk()
                val ctxPrev = if (prev == null) START_MARKER else Norm.of(lang, prev)
                if (ctxPrev.isNotEmpty()) {
                    bigrams += ctxPrev to tok
                }
                if (prev2 != null && prev != null) {
                    val n2 = Norm.of(lang, prev2)
                    val n1 = Norm.of(lang, prev)
                    if (n2.isNotEmpty() && n1.isNotEmpty()) {
                        trigrams += Triple(n2, n1, tok)
                    }
                }
                prev2 = prev
                prev = tok
            }
        }

        if (words.isEmpty()) return null
        return ProcessedMessage(
            lang = lang,
            dedupHash = hash,
            isHoldout = isHoldout,
            words = words,
            bigrams = bigrams,
            trigrams = trigrams
        )
    }

    private fun tokenizeSegment(segment: String, lang: String, keepDiacritics: Boolean): List<String> {
        val out = ArrayList<String>()
        val sb = StringBuilder()
        fun flush() {
            if (sb.isEmpty()) return
            var tok = sb.toString().trim('\'', '\u2019', '-', '_')
            sb.setLength(0)
            if (lang == "ar" && !keepDiacritics) {
                tok = stripArabicDiacritics(tok)
            }
            if (isValidWord(tok) && !isHtmlEntityArtifactToken(tok) && isWordInLangScript(lang, tok)) {
                out += tok
            }
        }

        for (c in segment) {
            val isWordChar = when (lang) {
                "ar" -> isArabicLetter(c) || isArabicDiacriticOrTatweel(c) || c.isDigit()
                else -> isLatinLetter(c) || c.isDigit() || c == '\'' || c == '\u2019'
            }
            if (isWordChar) {
                sb.append(c)
            } else {
                flush()
            }
        }
        flush()
        return out
    }

    /** Fast deterministic 64-bit FNV-1a hash for compact deduplication & holdout split. */
    fun hash64(text: String): Long {
        var h = -0x340d631b7bdddcdbL // 0xcbf29ce484222325L
        val prime = 0x100000001b3L
        for (i in text.indices) {
            h = h xor text[i].code.toLong()
            h *= prime
        }
        return h
    }

    @Suppress("unused")
    private fun sha256Prefix(text: String): Long {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        var v = 0L
        for (i in 0 until 8) v = (v shl 8) or (digest[i].toLong() and 0xFFL)
        return v
    }
}
