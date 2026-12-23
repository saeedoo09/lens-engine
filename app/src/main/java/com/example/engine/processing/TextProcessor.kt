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

    private val URL_REGEX = Regex("""(?i)\b(?:https?://|www\.)\S+|\b[a-z0-9-]+\.(?:com|net|org|io|eg|me|co|edu|gov|app)(?:/\S*)?""")
    private val EMAIL_REGEX = Regex("""(?i)[a-z0-9._%+-]+@[a-z0-9.-]+\.[a-z]{2,}""")
    private val PHONE_REGEX = Regex("""\+?\d[\d\s\-().]{6,}\d""")
    private val INVISIBLE_REGEX = Regex("""[\u200B-\u200F\u202A-\u202E\u2060-\u206F\uFEFF]""")
    private val SPACE_REGEX = Regex("""\s+""")
    private val SENTENCE_SPLIT_REGEX = Regex("""[.!?؟\n\r]+""")

    fun cleanMessage(raw: String, options: Options): String {
        var text = raw.replace(INVISIBLE_REGEX, "")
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
                c in '\u0600'..'\u06FF' || c in '\u0750'..'\u077F' || c in '\u08A0'..'\u08FF' -> ar++
                c in 'a'..'z' || c in 'A'..'Z' || c in '\u00C0'..'\u024F' -> lat++
            }
        }
        if (ar == 0 && lat == 0) return null
        return if (ar >= lat) "ar" else "en"
    }

    fun isValidWord(word: String): Boolean {
        if (word.isEmpty() || word.length > MAX_WORD_LEN) return false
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

    fun process(raw: String, options: Options): ProcessedMessage? {
        val cleaned = cleanMessage(raw, options)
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
            var tok = sb.toString().trim('\'', '’', '-', '_')
            sb.setLength(0)
            if (lang == "ar" && !keepDiacritics) {
                tok = stripArabicDiacritics(tok)
            }
            if (isValidWord(tok)) {
                out += tok
            }
        }

        for (c in segment) {
            val isWordChar = c.isLetter() ||
                c.isDigit() ||
                c == '\'' || c == '’' ||
                (lang == "ar" && (c in 'ً'..'ْ' || c in '\u0653'..'\u0655' || c == '\u0670' || c == 'ـ'))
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
