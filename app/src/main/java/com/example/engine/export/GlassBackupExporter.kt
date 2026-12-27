package com.example.engine.export

import com.example.data.ImportedFileEntity
import com.example.engine.lens.Norm
import com.example.engine.processing.ChatParserRegistry
import com.example.engine.processing.ChatProcessorEngine
import com.example.engine.processing.EncodingDetector
import com.example.engine.processing.TextProcessor
import java.io.BufferedWriter
import java.io.File
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.nio.charset.Charset

/**
 * Exports `glass-keyboard-backup.txt` matching Glass Keyboard's `Dictionary.kt` contract:
 * - First line: `#glass-keyboard-backup 1`
 * - Sections:
 *   - `@@ learned_{ar,en}.tsv` (`word\tcount`)
 *   - `@@ bigram_{ar,en}.tsv` (`prev\tword\tcount`)
 *   - `@@ trigram_{ar,en}.tsv` (`prev2 prev\tword\tcount`)
 * - Uses ONLY the user's own messages (`mySenders`), skipping `excludedFileIds` and `unknown_json`.
 * - Normalization (`Norm.of`) and sentence-start marker (`^`) match `Dictionary.kt` exactly.
 * - Keeps at most [MAX_LEARNED_WORDS] (20,000) words per language, [MAX_BIGRAMS] (30,000) bigrams,
 *   and [MAX_TRIGRAMS] (20,000) trigrams (matching `Dictionary.kt` `MAX_LEARNED` / `ubi` / `uti`).
 * - Drops link messages and `http`/`https`/`www` tokens; caps >3 repeats only on long messages
 *   (>5 words), keeping real frequency for short replies sent by the user.
 */
object GlassBackupExporter {
    const val HEADER = "#glass-keyboard-backup 1"
    const val FILE_NAME = "glass-keyboard-backup.txt"
    const val MAX_LEARNED_WORDS = 20_000
    const val MAX_BIGRAMS = 30_000
    const val MAX_TRIGRAMS = 20_000
    private const val SEP = '\u0001'
    private val SUPPORTED_LANGS = listOf("ar", "en")

    data class BackupSummary(
        val messagesUsed: Int,
        val arWords: Int,
        val enWords: Int,
        val arBigrams: Int,
        val enBigrams: Int,
        val arTrigrams: Int,
        val enTrigrams: Int,
        val sectionCount: Int
    )

    private class LangCounts {
        val words = HashMap<String, Int>(4096)
        val bigrams = HashMap<Pair<String, String>, Int>(4096)
        val trigrams = HashMap<Pair<String, String>, Int>(4096)
    }

    /** Matches Dictionary.kt `safe(s)` + `learn()` validation rules. */
    fun isSafeToken(s: String): Boolean =
        s.isNotBlank() && s.none { it == '\t' || it == '\n' || it == '\r' || it == SEP }

    fun isSafeWord(w: String): Boolean =
        isSafeToken(w) && w.length <= TextProcessor.MAX_WORD_LEN && w.none { it.isDigit() }

    /** Normalizes a context token exactly like Dictionary.kt `nk(s)`, preserving sentence-start `^`. */
    fun normalizeContext(lang: String, token: String): String =
        if (token == TextProcessor.START_MARKER) TextProcessor.START_MARKER else Norm.of(lang, token)

    fun export(
        output: OutputStream,
        files: List<ImportedFileEntity>,
        mySenders: Set<String>?,
        excludedFileIds: Set<Long> = emptySet(),
        keepDiacritics: Boolean = true,
        cleanText: Boolean = true,
        removeEmpty: Boolean = true,
        isCancelled: () -> Boolean = { false }
    ): BackupSummary {
        val normalizedMine = mySenders?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()
        val langData = mapOf("ar" to LangCounts(), "en" to LangCounts())
        val longRepeatCounts = HashMap<Long, Int>(4096)
        val options = TextProcessor.Options(
            cleanText = cleanText,
            removeEmpty = removeEmpty,
            removeDuplicates = false, // Short replies sent by me must keep their real frequency
            keepDiacritics = keepDiacritics
        )

        var messagesUsed = 0
        for (entity in files) {
            if (isCancelled()) break
            if (entity.id in excludedFileIds) continue
            val file = File(entity.storedPath)
            if (!file.isFile) continue

            val charset = runCatching { Charset.forName(entity.encoding) }.getOrElse { EncodingDetector.detect(file) }
            val parser = ChatParserRegistry.selectParser(file, charset)
            if (parser.id == "unknown_json") continue

            parser.parseWithSender(
                file = file,
                charset = charset,
                skipLines = 0L,
                isCancelled = isCancelled,
                onMessage = { sender, rawMsg, _ ->
                    // Strictly use ONLY my messages whenever mySenders is provided
                    if (normalizedMine != null) {
                        val s = sender?.trim()
                        if (s.isNullOrEmpty() || s !in normalizedMine) return@parseWithSender
                    }
                    val processed = TextProcessor.process(rawMsg, options) ?: return@parseWithSender
                    val counts = langData[processed.lang] ?: return@parseWithSender

                    // Cap >3 repeats only for long messages (>5 words); short replies keep real frequency
                    if (processed.words.size > ChatProcessorEngine.SHORT_MESSAGE_MAX_WORDS) {
                        val next = (longRepeatCounts[processed.dedupHash] ?: 0) + 1
                        longRepeatCounts[processed.dedupHash] = next
                        if (next > ChatProcessorEngine.MAX_MESSAGE_REPEATS) return@parseWithSender
                    }

                    messagesUsed++
                    for (w in processed.words) {
                        if (isSafeWord(w)) {
                            counts.words[w] = (counts.words[w] ?: 0) + 1
                        }
                    }
                    for ((prevRaw, nextWord) in processed.bigrams) {
                        if (!isSafeWord(nextWord)) continue
                        val bk = normalizeContext(processed.lang, prevRaw)
                        if (!isSafeToken(bk)) continue
                        val key = bk to nextWord
                        counts.bigrams[key] = (counts.bigrams[key] ?: 0) + 1
                    }
                    for ((prev2Raw, prev1Raw, nextWord) in processed.trigrams) {
                        if (!isSafeWord(nextWord)) continue
                        val n2 = normalizeContext(processed.lang, prev2Raw)
                        val n1 = normalizeContext(processed.lang, prev1Raw)
                        if (!isSafeToken(n2) || !isSafeToken(n1)) continue
                        val key = "$n2 $n1" to nextWord
                        counts.trigrams[key] = (counts.trigrams[key] ?: 0) + 1
                    }
                }
            )
        }

        val sortedWords = HashMap<String, List<Map.Entry<String, Int>>>()
        val sortedBigrams = HashMap<String, List<Map.Entry<Pair<String, String>, Int>>>()
        val sortedTrigrams = HashMap<String, List<Map.Entry<Pair<String, String>, Int>>>()
        for (lang in SUPPORTED_LANGS) {
            val data = langData.getValue(lang)
            sortedWords[lang] = data.words.entries
                .sortedWith(compareByDescending<Map.Entry<String, Int>> { it.value }.thenBy { it.key })
                .take(MAX_LEARNED_WORDS)
            sortedBigrams[lang] = data.bigrams.entries
                .sortedWith(compareByDescending<Map.Entry<Pair<String, String>, Int>> { it.value }.thenBy { it.key.first }.thenBy { it.key.second })
                .take(MAX_BIGRAMS)
            sortedTrigrams[lang] = data.trigrams.entries
                .sortedWith(compareByDescending<Map.Entry<Pair<String, String>, Int>> { it.value }.thenBy { it.key.first }.thenBy { it.key.second })
                .take(MAX_TRIGRAMS)
        }

        var sectionCount = 0
        BufferedWriter(OutputStreamWriter(output, Charsets.UTF_8)).use { w ->
            w.write(HEADER)
            w.write("\n")
            for (lang in SUPPORTED_LANGS) {
                val words = sortedWords.getValue(lang)
                if (words.isNotEmpty()) {
                    sectionCount++
                    w.write("@@ learned_$lang.tsv\n")
                    for (e in words) {
                        w.write(e.key)
                        w.write("\t")
                        w.write(e.value.toString())
                        w.write("\n")
                    }
                }
                val bigrams = sortedBigrams.getValue(lang)
                if (bigrams.isNotEmpty()) {
                    sectionCount++
                    w.write("@@ bigram_$lang.tsv\n")
                    for (e in bigrams) {
                        w.write(e.key.first)
                        w.write("\t")
                        w.write(e.key.second)
                        w.write("\t")
                        w.write(e.value.toString())
                        w.write("\n")
                    }
                }
                val trigrams = sortedTrigrams.getValue(lang)
                if (trigrams.isNotEmpty()) {
                    sectionCount++
                    w.write("@@ trigram_$lang.tsv\n")
                    for (e in trigrams) {
                        w.write(e.key.first)
                        w.write("\t")
                        w.write(e.key.second)
                        w.write("\t")
                        w.write(e.value.toString())
                        w.write("\n")
                    }
                }
            }
        }

        return BackupSummary(
            messagesUsed = messagesUsed,
            arWords = sortedWords.getValue("ar").size,
            enWords = sortedWords.getValue("en").size,
            arBigrams = sortedBigrams.getValue("ar").size,
            enBigrams = sortedBigrams.getValue("en").size,
            arTrigrams = sortedTrigrams.getValue("ar").size,
            enTrigrams = sortedTrigrams.getValue("en").size,
            sectionCount = sectionCount
        )
    }
}
