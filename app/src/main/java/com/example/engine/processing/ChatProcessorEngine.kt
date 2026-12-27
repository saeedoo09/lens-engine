package com.example.engine.processing

import androidx.sqlite.db.SupportSQLiteDatabase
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
        const val BATCH_MESSAGES = 2_000
        const val MAX_MESSAGE_REPEATS = 3
        const val SHORT_MESSAGE_MAX_WORDS = 5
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

    data class TimingBreakdown(
        val parseMs: Long,
        val tokenizeMs: Long,
        val dbWriteMs: Long,
        val totalMs: Long
    )

    @Volatile var lastTiming: TimingBreakdown? = null
        private set

    suspend fun processAll(
        options: TextProcessor.Options,
        resetFirst: Boolean = false,
        allowedSenders: Set<String>? = null,
        excludedFileIds: Set<Long> = emptySet(),
        useOptimizedSql: Boolean = true,
        onlyMyMessages: Boolean = allowedSenders != null,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, fileName: String, messagesSoFar: Int) -> Unit)? = null
    ): ProcessStats {
        val totalStartNs = System.nanoTime()
        var parseNs = 0L
        var tokenizeNs = 0L
        var dbWriteNs = 0L

        val dao = database.dao()
        val sqLiteDb = database.openHelper.writableDatabase
        ensureRepeatCountsTable(sqLiteDb)
        if (useOptimizedSql) {
            runCatching { sqLiteDb.execSQL("PRAGMA synchronous = NORMAL") }
        }
        val useUpsert = useOptimizedSql && supportsSqliteUpsert(sqLiteDb)

        if (resetFirst) {
            dao.clearWordCounts()
            dao.clearBigramCounts()
            dao.clearTrigramCounts()
            dao.clearSeenMessages()
            dao.clearHoldout()
            sqLiteDb.execSQL("DELETE FROM message_repeat_counts")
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

        val normalizedAllowed = allowedSenders?.map { it.trim() }?.filter { it.isNotEmpty() }?.toSet()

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
            if (useUpsert) {
                "INSERT INTO word_counts(lang, word, count) VALUES(?, ?, ?) " +
                    "ON CONFLICT(lang, word) DO UPDATE SET count = count + excluded.count"
            } else {
                "INSERT OR REPLACE INTO word_counts(lang, word, count) " +
                    "VALUES(?, ?, COALESCE((SELECT count FROM word_counts WHERE lang = ? AND word = ?), 0) + ?)"
            }
        )
        val insertBigramStmt = sqLiteDb.compileStatement(
            if (useUpsert) {
                "INSERT INTO bigram_counts(lang, prev, next, count) VALUES(?, ?, ?, ?) " +
                    "ON CONFLICT(lang, prev, next) DO UPDATE SET count = count + excluded.count"
            } else {
                "INSERT OR REPLACE INTO bigram_counts(lang, prev, next, count) " +
                    "VALUES(?, ?, ?, COALESCE((SELECT count FROM bigram_counts WHERE lang = ? AND prev = ? AND next = ?), 0) + ?)"
            }
        )
        val insertTrigramStmt = sqLiteDb.compileStatement(
            if (useUpsert) {
                "INSERT INTO trigram_counts(lang, prev2, prev, next, count) VALUES(?, ?, ?, ?, ?) " +
                    "ON CONFLICT(lang, prev2, prev, next) DO UPDATE SET count = count + excluded.count"
            } else {
                "INSERT OR REPLACE INTO trigram_counts(lang, prev2, prev, next, count) " +
                    "VALUES(?, ?, ?, ?, COALESCE((SELECT count FROM trigram_counts WHERE lang = ? AND prev2 = ? AND prev = ? AND next = ?), 0) + ?)"
            }
        )
        val insertSeenStmt = sqLiteDb.compileStatement("INSERT OR IGNORE INTO seen_messages(hash) VALUES(?)")
        val insertRepeatStmt = sqLiteDb.compileStatement(
            if (useUpsert) {
                "INSERT INTO message_repeat_counts(hash, count) VALUES(?, ?) " +
                    "ON CONFLICT(hash) DO UPDATE SET count = count + excluded.count"
            } else {
                "INSERT OR REPLACE INTO message_repeat_counts(hash, count) " +
                    "VALUES(?, COALESCE((SELECT count FROM message_repeat_counts WHERE hash = ?), 0) + ?)"
            }
        )
        val insertHoldoutStmt = sqLiteDb.compileStatement(
            "INSERT INTO holdout_samples(lang, prev2, prev, target) VALUES(?, ?, ?, ?)"
        )

        try {
            for (fileEntity in pending) {
                if (isCancelled()) break

                if (fileEntity.id in excludedFileIds) {
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "done",
                        messages = 0,
                        dups = 0,
                        words = 0,
                        pairs = 0,
                        lines = 0L,
                        encoding = fileEntity.encoding,
                        errorCode = "excluded"
                    )
                    filesDone++
                    continue
                }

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
                if (parser.id != fileEntity.format) {
                    sqLiteDb.execSQL("UPDATE imported_files SET format = ? WHERE id = ?", arrayOf<Any>(parser.id, fileEntity.id))
                }

                // Never guess an unknown JSON layout silently
                if (parser.id == "unknown_json") {
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "done",
                        messages = 0,
                        dups = 0,
                        words = 0,
                        pairs = 0,
                        lines = 0L,
                        encoding = charset.name(),
                        errorCode = "unknown_json"
                    )
                    filesDone++
                    val pct = ((filesDone.toFloat() / maxOf(files.size, 1)) * 100f).toInt().coerceIn(0, 100)
                    onProgress?.invoke(pct, fileEntity.fileName, totalMessagesAll)
                    continue
                }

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
                val repeatDeltaBatch = HashMap<Long, Int>(4096)
                val holdoutBatch = ArrayList<HoldoutRow>(256)
                val pendingMessages = ArrayList<Pair<TextProcessor.ProcessedMessage, Boolean>>(BATCH_MESSAGES)
                var batchMsgCount = 0

                // Cache prior DB counts in-batch when using optimized path
                val priorSeenCache = HashMap<Long, Boolean>(if (useOptimizedSql) 4096 else 16)
                val priorRepeatCache = HashMap<Long, Int>(if (useOptimizedSql) 4096 else 16)

                fun addProcessedToBatches(processed: TextProcessor.ProcessedMessage) {
                    fMessages++
                    totalMessagesAll++
                    if (processed.isHoldout) {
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
                }

                fun flushBatch(newStatus: String) {
                    if (wordsBatch.isEmpty() && bigramsBatch.isEmpty() && trigramsBatch.isEmpty() &&
                        seenBatch.isEmpty() && repeatDeltaBatch.isEmpty() && holdoutBatch.isEmpty() &&
                        pendingMessages.isEmpty()
                    ) {
                        return
                    }
                    val tDb0 = System.nanoTime()
                    sqLiteDb.beginTransactionNonExclusive()
                    try {
                        if (useOptimizedSql && pendingMessages.isNotEmpty()) {
                            // Batch-resolve prior seen/repeat states inside one transaction
                            val allHashes = pendingMessages.map { it.first.dedupHash }.distinct()
                            val cappedHashes = pendingMessages.asSequence()
                                .filter { it.second }
                                .map { it.first.dedupHash }
                                .distinct()
                                .filter { it !in priorRepeatCache }
                                .toList()
                            if (cappedHashes.isNotEmpty()) {
                                loadRepeatCountsBatch(sqLiteDb, cappedHashes, priorRepeatCache)
                            }
                            if (options.removeDuplicates) {
                                val missingSeen = allHashes.filter { it !in priorSeenCache }
                                if (missingSeen.isNotEmpty()) {
                                    loadSeenBatch(sqLiteDb, missingSeen, priorSeenCache)
                                }
                            }
                            for ((processed, capRepeats) in pendingMessages) {
                                val h = processed.dedupHash
                                var spamRepeated = false
                                if (capRepeats) {
                                    val prevRepeats = priorRepeatCache[h] ?: 0
                                    val nextRepeats = prevRepeats + 1
                                    priorRepeatCache[h] = nextRepeats
                                    repeatDeltaBatch[h] = (repeatDeltaBatch[h] ?: 0) + 1
                                    spamRepeated = nextRepeats > MAX_MESSAGE_REPEATS
                                }

                                val seenAlready = options.removeDuplicates && (priorSeenCache[h] == true)
                                if (seenAlready || spamRepeated) {
                                    fDups++
                                    totalDupsAll++
                                } else {
                                    if (options.removeDuplicates) {
                                        priorSeenCache[h] = true
                                        seenBatch.add(h)
                                    }
                                    addProcessedToBatches(processed)
                                }
                            }
                            pendingMessages.clear()
                        }

                        if (useUpsert) {
                            for ((k, c) in wordsBatch) {
                                insertWordStmt.bindString(1, k.first)
                                insertWordStmt.bindString(2, k.second)
                                insertWordStmt.bindLong(3, c.toLong())
                                insertWordStmt.executeInsert()
                            }
                            for ((k, c) in bigramsBatch) {
                                insertBigramStmt.bindString(1, k.first)
                                insertBigramStmt.bindString(2, k.second)
                                insertBigramStmt.bindString(3, k.third)
                                insertBigramStmt.bindLong(4, c.toLong())
                                insertBigramStmt.executeInsert()
                            }
                            for ((k, c) in trigramsBatch) {
                                insertTrigramStmt.bindString(1, k[0])
                                insertTrigramStmt.bindString(2, k[1])
                                insertTrigramStmt.bindString(3, k[2])
                                insertTrigramStmt.bindString(4, k[3])
                                insertTrigramStmt.bindLong(5, c.toLong())
                                insertTrigramStmt.executeInsert()
                            }
                            for ((h, delta) in repeatDeltaBatch) {
                                insertRepeatStmt.bindLong(1, h)
                                insertRepeatStmt.bindLong(2, delta.toLong())
                                insertRepeatStmt.executeInsert()
                            }
                        } else {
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
                            for ((h, delta) in repeatDeltaBatch) {
                                insertRepeatStmt.bindLong(1, h)
                                insertRepeatStmt.bindLong(2, h)
                                insertRepeatStmt.bindLong(3, delta.toLong())
                                insertRepeatStmt.executeInsert()
                            }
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
                    repeatDeltaBatch.clear()
                    holdoutBatch.clear()
                    priorSeenCache.clear()
                    priorRepeatCache.clear()
                    batchMsgCount = 0

                    val updateStmt = sqLiteDb.compileStatement(
                        "UPDATE imported_files SET status = ?, messageCount = ?, duplicateCount = ?, " +
                            "wordCount = ?, pairCount = ?, processedLines = ?, encoding = ?, errorCode = NULL WHERE id = ?"
                    )
                    updateStmt.use { s ->
                        s.bindString(1, newStatus)
                        s.bindLong(2, fMessages.toLong())
                        s.bindLong(3, fDups.toLong())
                        s.bindLong(4, fWords.toLong())
                        s.bindLong(5, fPairs.toLong())
                        s.bindLong(6, fLines)
                        s.bindString(7, charset.name())
                        s.bindLong(8, fileEntity.id)
                        s.executeUpdateDelete()
                    }
                    dbWriteNs += (System.nanoTime() - tDb0)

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
                    val tParseStart = System.nanoTime()
                    var callbackNs = 0L
                    parser.parseWithSender(
                        file = file,
                        charset = charset,
                        skipLines = fLines,
                        isCancelled = isCancelled,
                        onMessage = { sender, rawMsg, cursorLine ->
                            val tCb0 = System.nanoTime()
                            fLines = cursorLine
                            val s = sender?.trim()
                            val isFromMe = normalizedAllowed != null && !s.isNullOrEmpty() && s in normalizedAllowed
                            if (onlyMyMessages && normalizedAllowed != null && !isFromMe) {
                                callbackNs += (System.nanoTime() - tCb0)
                                return@parseWithSender
                            }
                            if (SystemMessageFilter.isSystemMessage(TextProcessor.decodeHtmlEntities(rawMsg))) {
                                fSystem++
                                totalSystemSkipped++
                                systemSkippedByFile[fileEntity.id] = fSystem
                                callbackNs += (System.nanoTime() - tCb0)
                                return@parseWithSender
                            }
                            val processed = TextProcessor.process(rawMsg, options)
                            if (processed == null) {
                                callbackNs += (System.nanoTime() - tCb0)
                                return@parseWithSender
                            }
                            tokenizeNs += (System.nanoTime() - tCb0)

                            // Cap repeats > 3 only for long messages (> 5 words) or senders other than me.
                            // Short replies sent by me (or when no sender names are picked) keep their real frequency.
                            val isOtherSender = normalizedAllowed != null && !isFromMe
                            val capRepeats = processed.words.size > SHORT_MESSAGE_MAX_WORDS || isOtherSender

                            if (useOptimizedSql) {
                                pendingMessages += processed to capRepeats
                                if (++batchMsgCount >= BATCH_MESSAGES) {
                                    val tFlush0 = System.nanoTime()
                                    flushBatch("processing")
                                    callbackNs += (System.nanoTime() - tFlush0)
                                }
                            } else {
                                val h = processed.dedupHash
                                var spamRepeated = false
                                if (capRepeats) {
                                    val prevRepeats = (priorRepeatCache[h] ?: getRepeatCount(sqLiteDb, h))
                                    val nextRepeats = prevRepeats + 1
                                    priorRepeatCache[h] = nextRepeats
                                    repeatDeltaBatch[h] = (repeatDeltaBatch[h] ?: 0) + 1
                                    spamRepeated = nextRepeats > MAX_MESSAGE_REPEATS
                                }

                                val seenAlready = options.removeDuplicates && (
                                    !seenBatch.add(h) || existsInSeenTable(sqLiteDb, h)
                                )
                                if (seenAlready || spamRepeated) {
                                    fDups++
                                    totalDupsAll++
                                } else {
                                    addProcessedToBatches(processed)
                                    if (++batchMsgCount >= BATCH_MESSAGES) {
                                        val tFlush0 = System.nanoTime()
                                        flushBatch("processing")
                                        callbackNs += (System.nanoTime() - tFlush0)
                                    }
                                }
                            }
                            callbackNs += (System.nanoTime() - tCb0)
                        }
                    )
                    parseNs += (System.nanoTime() - tParseStart - callbackNs).coerceAtLeast(0L)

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

                    flushBatch("done")
                    val finalErr = if (fMessages == 0) "zero_messages" else null
                    systemSkippedByFile[fileEntity.id] = fSystem
                    dao.updateFileProgress(
                        id = fileEntity.id,
                        status = "done",
                        messages = fMessages,
                        dups = fDups,
                        words = fWords,
                        pairs = fPairs,
                        lines = fLines,
                        encoding = charset.name(),
                        errorCode = finalErr
                    )
                    filesDone++
                    val pct = ((filesDone.toFloat() / maxOf(files.size, 1)) * 100f).toInt().coerceIn(0, 100)
                    onProgress?.invoke(pct, fileEntity.fileName, totalMessagesAll)
                } catch (_: Throwable) {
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
            insertRepeatStmt.close()
            insertHoldoutStmt.close()
        }

        lastTiming = TimingBreakdown(
            parseMs = parseNs / 1_000_000L,
            tokenizeMs = tokenizeNs / 1_000_000L,
            dbWriteMs = dbWriteNs / 1_000_000L,
            totalMs = (System.nanoTime() - totalStartNs) / 1_000_000L
        )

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

    private fun ensureRepeatCountsTable(db: SupportSQLiteDatabase) {
        db.execSQL("CREATE TABLE IF NOT EXISTS message_repeat_counts (hash INTEGER PRIMARY KEY NOT NULL, count INTEGER NOT NULL)")
    }

    private fun supportsSqliteUpsert(db: SupportSQLiteDatabase): Boolean = runCatching {
        db.query("SELECT sqlite_version()").use { c ->
            if (!c.moveToFirst()) return false
            val parts = c.getString(0).split('.').map { it.toIntOrNull() ?: 0 }
            val major = parts.getOrElse(0) { 0 }
            val minor = parts.getOrElse(1) { 0 }
            major > 3 || (major == 3 && minor >= 24)
        }
    }.getOrDefault(false)

    private fun loadSeenBatch(db: SupportSQLiteDatabase, hashes: List<Long>, out: HashMap<Long, Boolean>) {
        for (chunk in hashes.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array<Any>(chunk.size) { chunk[it] }
            db.query("SELECT hash FROM seen_messages WHERE hash IN ($placeholders)", args).use { c ->
                while (c.moveToNext()) out[c.getLong(0)] = true
            }
            for (h in chunk) out.putIfAbsent(h, false)
        }
    }

    private fun loadRepeatCountsBatch(db: SupportSQLiteDatabase, hashes: List<Long>, out: HashMap<Long, Int>) {
        for (chunk in hashes.chunked(400)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val args = Array<Any>(chunk.size) { chunk[it] }
            db.query("SELECT hash, count FROM message_repeat_counts WHERE hash IN ($placeholders)", args).use { c ->
                while (c.moveToNext()) out[c.getLong(0)] = c.getInt(1)
            }
            for (h in chunk) out.putIfAbsent(h, 0)
        }
    }

    private fun getRepeatCount(db: SupportSQLiteDatabase, hash: Long): Int {
        db.query("SELECT count FROM message_repeat_counts WHERE hash = ? LIMIT 1", arrayOf(hash)).use { c ->
            return if (c.moveToFirst()) c.getInt(0) else 0
        }
    }

    private fun existsInSeenTable(db: SupportSQLiteDatabase, hash: Long): Boolean {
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
