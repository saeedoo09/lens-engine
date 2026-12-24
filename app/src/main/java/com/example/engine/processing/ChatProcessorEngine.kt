package com.example.engine.processing

import com.example.data.ImportedFileEntity
import com.example.data.TrainerDatabase
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.charset.Charset

/**
 * Streams imported chat files through [ChatParserRegistry] + [TextProcessor] and aggregates
 * counts into SQLite/Room in bounded 2,000-message transactions so 500,000+ messages run in
 * flat memory, remain resumable via per-file line checkpoints, and report live progress.
 */
class ChatProcessorEngine(
    private val database: TrainerDatabase
) {
    companion object {
        private const val BATCH_MESSAGES = 2_000
    }

    data class ProcessStats(
        val filesProcessed: Int,
        val messages: Int,
        val duplicates: Int,
        val words: Int,
        val pairs: Int,
        val systemSkipped: Int = 0,
        val systemSkippedByFile: Map<Long, Int> = emptyMap()
    )

    suspend fun processAll(
        options: TextProcessor.Options,
        resetFirst: Boolean = false,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, fileName: String, messagesSoFar: Int) -> Unit)? = null
    ): ProcessStats {
        val dao = database.dao()
        val sqLiteDb = database.openHelper.writableDatabase

        if (resetFirst) {
            dao.clearWordCounts()
            dao.clearBigramCounts()
            dao.clearTrigramCounts()
            dao.clearSeenMessages()
            dao.clearHoldout()
            val all = dao.getAllFiles()
            for (f in all) {
                dao.updateFileProgress(
                    id = f.id,
                    status = "pending",
                    messages = 0,
                    dups = 0,
                    words = 0,
                    pairs = 0,
                    lines = 0L,
                    encoding = f.encoding,
                    errorCode = null
                )
            }
        }

        val files = dao.getAllFiles()
        val pending = files.filter { it.status != "done" }
        var totalMessagesAll = files.sumOf { it.messageCount }
        var totalDupsAll = files.sumOf { it.duplicateCount }
        var totalWordsAll = files.sumOf { it.wordCount }
        var totalPairsAll = files.sumOf { it.pairCount }
        var filesDone = files.count { it.status == "done" }
        var totalSystemSkipped = 0
        val systemSkippedByFile = LinkedHashMap<Long, Int>()

        val insertWordStmt = sqLiteDb.compileStatement(
            "INSERT OR REPLACE INTO word_counts(lang, word, count) " +
                "VALUES(?, ?, COALESCE((SELECT count FROM word_counts WHERE lang = ? AND word = ?), 0) + ?)"
        )
        val insertBigramStmt = sqLiteDb.compileStatement(
            "INSERT OR REPLACE INTO bigram_counts(lang, prev, next, count) " +
                "VALUES(?, ?, ?, COALESCE((SELECT count FROM bigram_counts WHERE lang = ? AND prev = ? AND next = ?), 0) + ?)"
        )
        val insertTrigramStmt = sqLiteDb.compileStatement(
            "INSERT OR REPLACE INTO trigram_counts(lang, prev2, prev, next, count) " +
                "VALUES(?, ?, ?, ?, COALESCE((SELECT count FROM trigram_counts WHERE lang = ? AND prev2 = ? AND prev = ? AND next = ?), 0) + ?)"
        )
        val insertSeenStmt = sqLiteDb.compileStatement("INSERT OR IGNORE INTO seen_messages(hash) VALUES(?)")
        val insertHoldoutStmt = sqLiteDb.compileStatement(
            "INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES(?, ?, ?, ?)"
        )

        try {
            for (fileEntity in pending) {
                if (isCancelled()) break
                val file = File(fileEntity.storedPath)
                if (!file.isFile) {
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "error",
                        messages = fileEntity.messageCount,
                        dups = fileEntity.duplicateCount,
                        words = fileEntity.wordCount,
                        pairs = fileEntity.pairCount,
                        lines = fileEntity.processedLines,
                        encoding = fileEntity.encoding,
                        errorCode = "missing_file"
                    )
                    continue
                }

                val charset = runCatching { Charset.forName(fileEntity.encoding) }.getOrElse { EncodingDetector.detect(file) }
                val parser = ChatParserRegistry.selectParser(file, charset)

                var fMessages = fileEntity.messageCount
                var fDups = fileEntity.duplicateCount
                var fWords = fileEntity.wordCount
                var fPairs = fileEntity.pairCount
                var fLines = fileEntity.processedLines
                var fSystem = 0

                var committedMessages = fMessages
                var committedDups = fDups
                var committedWords = fWords
                var committedPairs = fPairs
                var committedLines = fLines
                var committedSystem = fSystem

                val wordsBatch = HashMap<Pair<String, String>, Int>(4096)
                val bigramsBatch = HashMap<Triple<String, String, String>, Int>(4096)
                val trigramsBatch = HashMap<List<String>, Int>(4096)
                val seenBatch = HashSet<Long>(4096)
                val holdoutBatch = ArrayList<HoldoutRow>(256)
                var batchMsgCount = 0

                fun flushBatch(newStatus: String, errorCode: String? = null) {
                    if (wordsBatch.isEmpty() && bigramsBatch.isEmpty() && trigramsBatch.isEmpty() &&
                        seenBatch.isEmpty() && holdoutBatch.isEmpty()
                    ) {
                        return
                    }
                    sqLiteDb.beginTransactionNonExclusive()
                    try {
                        for ((k, c) in wordsBatch) {
                            insertWordStmt.bindString(1, k.first)
                            insertWordStmt.bindString(2, k.second)
                            insertWordStmt.bindString(3, k.first)
                            insertWordStmt.bindString(4, k.second)
                            insertWordStmt.bindLong(5, c.toLong())
                            insertWordStmt.executeInsert()
                        }
                        for ((k, c) in bigramsBatch) {
                            insertBigramStmt.bindString(1, k.first)
                            insertBigramStmt.bindString(2, k.second)
                            insertBigramStmt.bindString(3, k.third)
                            insertBigramStmt.bindString(4, k.first)
                            insertBigramStmt.bindString(5, k.second)
                            insertBigramStmt.bindString(6, k.third)
                            insertBigramStmt.bindLong(7, c.toLong())
                            insertBigramStmt.executeInsert()
                        }
                        for ((k, c) in trigramsBatch) {
                            insertTrigramStmt.bindString(1, k[0])
                            insertTrigramStmt.bindString(2, k[1])
                            insertTrigramStmt.bindString(3, k[2])
                            insertTrigramStmt.bindString(4, k[3])
                            insertTrigramStmt.bindString(5, k[0])
                            insertTrigramStmt.bindString(6, k[1])
                            insertTrigramStmt.bindString(7, k[2])
                            insertTrigramStmt.bindString(8, k[3])
                            insertTrigramStmt.bindLong(9, c.toLong())
                            insertTrigramStmt.executeInsert()
                        }
                        for (h in seenBatch) {
                            insertSeenStmt.bindLong(1, h)
                            insertSeenStmt.executeInsert()
                        }
                        for (hr in holdoutBatch) {
                            insertHoldoutStmt.bindString(1, hr.lang)
                            if (hr.prev2 != null) insertHoldoutStmt.bindString(2, hr.prev2) else insertHoldoutStmt.bindNull(2)
                            if (hr.prev != null) insertHoldoutStmt.bindString(3, hr.prev) else insertHoldoutStmt.bindNull(3)
                            insertHoldoutStmt.bindString(4, hr.target)
                            insertHoldoutStmt.executeInsert()
                        }
                        sqLiteDb.setTransactionSuccessful()
                    } finally {
                        sqLiteDb.endTransaction()
                    }

                    wordsBatch.clear()
                    bigramsBatch.clear()
                    trigramsBatch.clear()
                    seenBatch.clear()
                    holdoutBatch.clear()
                    batchMsgCount = 0

                    // Persist checkpoint after every flushed batch
                    val updateStmt = sqLiteDb.compileStatement(
                        "UPDATE imported_files SET status = ?, messageCount = ?, duplicateCount = ?, " +
                            "wordCount = ?, pairCount = ?, processedLines = ?, encoding = ?, errorCode = ? WHERE id = ?"
                    )
                    updateStmt.use { s ->
                        s.bindString(1, newStatus)
                        s.bindLong(2, fMessages.toLong())
                        s.bindLong(3, fDups.toLong())
                        s.bindLong(4, fWords.toLong())
                        s.bindLong(5, fPairs.toLong())
                        s.bindLong(6, fLines)
                        s.bindString(7, charset.name())
                        if (errorCode == null) s.bindNull(8) else s.bindString(8, errorCode)
                        s.bindLong(9, fileEntity.id)
                        s.executeUpdateDelete()
                    }

                    committedMessages = fMessages
                    committedDups = fDups
                    committedWords = fWords
                    committedPairs = fPairs
                    committedLines = fLines
                    committedSystem = fSystem
                    systemSkippedByFile[fileEntity.id] = fSystem

                    val pct = (((filesDone.toFloat() + 0.5f) / maxOf(files.size, 1)) * 100f).toInt().coerceIn(1, 99)
                    onProgress?.invoke(pct, fileEntity.fileName, totalMessagesAll)
                }

                dao.updateFileProgress(
                    id = fileEntity.id,
                    status = "processing",
                    messages = fMessages,
                    dups = fDups,
                    words = fWords,
                    pairs = fPairs,
                    lines = fLines,
                    encoding = charset.name(),
                    errorCode = null
                )

                try {
                    parser.parse(
                        file = file,
                        charset = charset,
                        skipLines = fLines,
                        isCancelled = isCancelled,
                        onMessage = { rawMsg, cursorLine ->
                            fLines = cursorLine
                            val decoded = TextProcessor.decodeHtmlEntities(rawMsg)
                            if (TextProcessor.isSystemMessage(decoded)) {
                                fSystem++
                                totalSystemSkipped++
                                systemSkippedByFile[fileEntity.id] = fSystem
                                return@parse
                            }
                            val processed = TextProcessor.process(decoded, options) ?: return@parse
                            if (options.removeDuplicates) {
                                val alreadySeen = !seenBatch.add(processed.dedupHash) ||
                                    existsInSeenTable(sqLiteDb, processed.dedupHash)
                                if (alreadySeen) {
                                    fDups++
                                    totalDupsAll++
                                    return@parse
                                }
                            }
                            fMessages++
                            totalMessagesAll++

                            if (processed.isHoldout) {
                                // Keep held-out 5% strictly out of training counts for honest Before/After testing
                                for (bg in processed.bigrams.take(20)) {
                                    holdoutBatch += HoldoutRow(
                                        lang = processed.lang,
                                        prev2 = null,
                                        prev = if (bg.first == TextProcessor.START_MARKER) null else bg.first,
                                        target = bg.second
                                    )
                                }
                                for (tg in processed.trigrams.take(20)) {
                                    holdoutBatch += HoldoutRow(
                                        lang = processed.lang,
                                        prev2 = tg.first,
                                        prev = tg.second,
                                        target = tg.third
                                    )
                                }
                            } else {
                                for (w in processed.words) {
                                    val key = processed.lang to w
                                    wordsBatch[key] = (wordsBatch[key] ?: 0) + 1
                                    fWords++
                                    totalWordsAll++
                                }
                                for ((a, b) in processed.bigrams) {
                                    val key = Triple(processed.lang, a, b)
                                    bigramsBatch[key] = (bigramsBatch[key] ?: 0) + 1
                                    fPairs++
                                    totalPairsAll++
                                }
                                for ((a, b, c) in processed.trigrams) {
                                    val key = listOf(processed.lang, a, b, c)
                                    trigramsBatch[key] = (trigramsBatch[key] ?: 0) + 1
                                }
                            }

                            if (++batchMsgCount >= BATCH_MESSAGES) {
                                flushBatch("processing")
                            }
                        }
                    )

                    if (isCancelled()) {
                        flushBatch("pending")
                        withContext(NonCancellable) {
                            dao.updateFileProgress(
                                id = fileEntity.id,
                                status = "pending",
                                messages = fMessages,
                                dups = fDups,
                                words = fWords,
                                pairs = fPairs,
                                lines = fLines,
                                encoding = charset.name(),
                                errorCode = null
                            )
                        }
                        break
                    }

                    val finalErrorCode = if (fMessages == 0) "zero_messages" else null
                    systemSkippedByFile[fileEntity.id] = fSystem
                    flushBatch("done", finalErrorCode)
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "done",
                        messages = fMessages,
                        dups = fDups,
                        words = fWords,
                        pairs = fPairs,
                        lines = fLines,
                        encoding = charset.name(),
                        errorCode = finalErrorCode
                    )
                    filesDone++
                    val pct = ((filesDone.toFloat() / maxOf(files.size, 1)) * 100f).toInt().coerceIn(0, 100)
                    onProgress?.invoke(pct, fileEntity.fileName, totalMessagesAll)
                } catch (t: Throwable) {
                    // Roll back in-memory counters to the last committed batch so unflushed messages are NEVER skipped on resume
                    totalMessagesAll -= (fMessages - committedMessages)
                    totalDupsAll -= (fDups - committedDups)
                    totalWordsAll -= (fWords - committedWords)
                    totalPairsAll -= (fPairs - committedPairs)
                    totalSystemSkipped -= (fSystem - committedSystem)
                    fSystem = committedSystem
                    systemSkippedByFile[fileEntity.id] = committedSystem
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "error",
                        messages = committedMessages,
                        dups = committedDups,
                        words = committedWords,
                        pairs = committedPairs,
                        lines = committedLines,
                        encoding = charset.name(),
                        errorCode = "parse_error"
                    )
                }
            }
        } finally {
            insertWordStmt.close()
            insertBigramStmt.close()
            insertTrigramStmt.close()
            insertSeenStmt.close()
            insertHoldoutStmt.close()
        }

        return ProcessStats(
            filesProcessed = filesDone,
            messages = totalMessagesAll,
            duplicates = totalDupsAll,
            words = totalWordsAll,
            pairs = totalPairsAll,
            systemSkipped = totalSystemSkipped,
            systemSkippedByFile = systemSkippedByFile
        )
    }

    private fun existsInSeenTable(db: androidx.sqlite.db.SupportSQLiteDatabase, hash: Long): Boolean {
        db.query("SELECT 1 FROM seen_messages WHERE hash = ? LIMIT 1", arrayOf(hash)).use { c ->
            return c.moveToFirst()
        }
    }

    private data class HoldoutRow(
        val lang: String,
        val prev2: String?,
        val prev: String?,
        val target: String
    )
}
