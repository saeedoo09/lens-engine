package com.example.engine.lens

import android.database.sqlite.SQLiteDatabase
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import java.util.zip.GZIPInputStream

/**
 * Disk-backed, streaming builder for GlassKeyboard `lex_<lang>.bin` (GLX1 v2) files.
 *
 * Unlike the in-memory `LexBuilder` (which keeps all entries, n-grams, and a doubling ByteArray on
 * the JVM heap and causes OOM on real GlassKeyboard archives), this builder:
 *  - streams `dict_<lang>` and `ngrams_<lang>` line-by-line (including `.gz`),
 *  - sorts and deduplicates words, norms, bigrams, and trigrams in a disposable scratch SQLite DB,
 *  - streams every binary section straight to disk with fixed 64 KB buffers,
 *  - checks [isCancelled] regularly and emits real progress.
 */
object StreamingLexBuilder {
    private const val IO_BUF = 64 * 1024
    private const val TX_BATCH = 5_000
    private const val LRU_CAP = 16_384

    class CancelledException : IOException("Operation cancelled")

    fun build(
        lang: String,
        dictFile: File,
        ngramsFile: File?,
        ownFiles: List<File>,
        outFile: File,
        workDir: File,
        isCancelled: () -> Boolean = { false },
        onProgress: ((fraction: Float) -> Unit)? = null
    ): LexGenBuilder.BuiltLexicon {
        workDir.mkdirs()
        outFile.parentFile?.mkdirs()

        val rt = Runtime.getRuntime()
        val heapBefore = usedHeapBytes(rt)
        val buildStart = System.nanoTime()

        val stamp = "${lang}_${System.nanoTime()}"
        val dbFile = File(workDir, "lex_work_$stamp.db")
        val tmpOut = File(outFile.parentFile, "${outFile.name}.tmp")
        val tempFiles = ArrayList<File>()
        fun newTemp(tag: String): File = File(workDir, "lex_${stamp}_$tag.tmp").also { tempFiles += it }

        val db = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        try {
            db.rawQuery("PRAGMA journal_mode=OFF", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA synchronous=OFF", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA temp_store=FILE", null).use { it.moveToFirst() }
            db.rawQuery("PRAGMA cache_size=-4000", null).use { it.moveToFirst() }

            createSchema(db)

            // 1. Load small own_<lang>.txt overrides (exact LexGen.kt semantics)
            val ownMap = LinkedHashMap<String, Int>()
            var ownRawCount = 0
            for (ownFile in ownFiles) {
                if (!ownFile.isFile) continue
                openLineStream(ownFile).useLines { lines ->
                    for (line in lines) {
                        checkCancel(isCancelled)
                        val tab = line.indexOf('\t')
                        val w = (if (tab >= 0) line.substring(0, tab) else line).trim()
                        if (w.isEmpty()) continue
                        ownRawCount++
                        val freq = if (tab >= 0) line.substring(tab + 1).substringBefore('\t').trim().toIntOrNull() ?: 150 else 150
                        if (!ownMap.containsKey(w)) ownMap[w] = freq
                    }
                }
            }
            onProgress?.invoke(0.05f)

            // 2. Stream dict_<lang> into scratch SQLite, applying withOwn merge on the fly
            val alphabetPresent = BooleanArray(65536)
            val pendingOwn = ownMap.entries.sortedByDescending { it.value }.toMutableList()
            var ord = 0

            val insertWord = db.compileStatement(
                "INSERT OR IGNORE INTO raw_words(word, freq, tier, norm, low, ord) VALUES(?, ?, ?, ?, ?, ?)"
            )
            val insertOwnStmt = db.compileStatement(
                "INSERT OR IGNORE INTO own_candidates(word, freq, ord) VALUES(?, ?, ?)"
            )
            val insertedOwn = HashSet<String>()
            var pendingIdx = 0
            var rowsInTx = 0
            var dictLinesRead = 0
            db.beginTransactionNonExclusive()
            try {
                openLineStream(dictFile).useLines { lines ->
                    for (line in lines) {
                        if (++dictLinesRead % 2000 == 0) checkCancel(isCancelled)
                        val p1 = line.indexOf('\t')
                        if (p1 <= 0) continue
                        val word = line.substring(0, p1)
                        val p2 = line.indexOf('\t', p1 + 1)
                        val freqStr = if (p2 >= 0) line.substring(p1 + 1, p2) else line.substring(p1 + 1)
                        val rawFreq = freqStr.trim().toIntOrNull() ?: 1
                        val tierStr = if (p2 >= 0) line.substring(p2 + 1).substringBefore('\t').trim() else ""
                        val rawTier = if (tierStr == "B") 1 else 0

                        // Insert any own words whose frequency strictly exceeds rawFreq (matches LexGen.withOwn)
                        while (pendingIdx < pendingOwn.size && pendingOwn[pendingIdx].value > rawFreq) {
                            val ownEntry = pendingOwn[pendingIdx++]
                            if (!insertedOwn.contains(ownEntry.key)) {
                                // Only insert if not going to be overridden later; actual overlap handled below via temp check
                                insertOwnStmt.bindString(1, ownEntry.key)
                                insertOwnStmt.bindLong(2, ownEntry.value.toLong())
                                insertOwnStmt.bindLong(3, (ord++).toLong())
                                insertOwnStmt.executeInsert()
                            }
                        }

                        val ownFreq = ownMap[word]
                        val finalFreq = if (ownFreq != null) maxOf(rawFreq, ownFreq) else rawFreq
                        val finalTier = if (ownFreq != null) 0 else rawTier
                        val norm = Norm.of(lang, word)
                        val low = lowKey(word)
                        markAlphabet(alphabetPresent, word, low, norm)

                        insertWord.bindString(1, word)
                        insertWord.bindLong(2, finalFreq.toLong())
                        insertWord.bindLong(3, finalTier.toLong())
                        insertWord.bindString(4, norm)
                        insertWord.bindString(5, low)
                        insertWord.bindLong(6, (ord++).toLong())
                        insertWord.executeInsert()
                        if (ownFreq != null) insertedOwn += word

                        if (++rowsInTx >= TX_BATCH) {
                            db.setTransactionSuccessful()
                            db.endTransaction()
                            db.beginTransactionNonExclusive()
                            rowsInTx = 0
                        }
                    }
                }
                while (pendingIdx < pendingOwn.size) {
                    val ownEntry = pendingOwn[pendingIdx++]
                    insertOwnStmt.bindString(1, ownEntry.key)
                    insertOwnStmt.bindLong(2, ownEntry.value.toLong())
                    insertOwnStmt.bindLong(3, (ord++).toLong())
                    insertOwnStmt.executeInsert()
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
                insertWord.close()
                insertOwnStmt.close()
            }

            // Merge any pending own candidates that were NOT already present in dict_<lang>
            if (ownMap.isNotEmpty()) {
                val mergeStmt = db.compileStatement(
                    "INSERT OR IGNORE INTO raw_words(word, freq, tier, norm, low, ord) VALUES(?, ?, 0, ?, ?, ?)"
                )
                db.beginTransactionNonExclusive()
                try {
                    db.rawQuery("SELECT word, freq, ord FROM own_candidates ORDER BY ord ASC", null).use { c ->
                        while (c.moveToNext()) {
                            val w = c.getString(0)
                            if (w in insertedOwn) continue
                            val f = c.getInt(1)
                            val o = c.getInt(2)
                            val norm = Norm.of(lang, w)
                            val low = lowKey(w)
                            markAlphabet(alphabetPresent, w, low, norm)
                            mergeStmt.bindString(1, w)
                            mergeStmt.bindLong(2, f.toLong())
                            mergeStmt.bindString(3, norm)
                            mergeStmt.bindString(4, low)
                            mergeStmt.bindLong(5, o.toLong())
                            mergeStmt.executeInsert()
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                    mergeStmt.close()
                }
            }
            onProgress?.invoke(0.25f)
            checkCancel(isCancelled)

            // 3. Build alphabet table (byte 0 unused, codes 1..255 sorted by char code)
            val alpha = CharArray(256)
            val code = IntArray(65536) { -1 }
            var alphaCount = 0
            for (ch in 0 until 65536) {
                if (alphabetPresent[ch]) {
                    if (alphaCount >= 255) {
                        throw IllegalArgumentException("$lang: more than 255 distinct characters in word list")
                    }
                    alphaCount++
                    alpha[alphaCount] = ch.toChar()
                    code[ch] = alphaCount
                }
            }

            // 4. Assign dense word ranks (0..N-1) sorted by freq DESC, ord ASC
            val wordOffFile = newTemp("word_off")
            val wordCharsFile = newTemp("word_chars")
            val freqFile = newTemp("freq")
            val tierFile = newTemp("tier")

            val insertRanked = db.compileStatement(
                "INSERT INTO words(word, rank, freq, tier, norm, low) VALUES(?, ?, ?, ?, ?, ?)"
            )
            var wordCount = 0
            var wordCharPos = 0
            rowsInTx = 0
            db.beginTransactionNonExclusive()
            DataOutputStream(BufferedOutputStream(FileOutputStream(wordOffFile), IO_BUF)).use { wOff ->
                BufferedOutputStream(FileOutputStream(wordCharsFile), IO_BUF).use { wCh ->
                    BufferedOutputStream(FileOutputStream(freqFile), IO_BUF).use { fOut ->
                        BufferedOutputStream(FileOutputStream(tierFile), IO_BUF).use { tOut ->
                            writeIntLE(wOff, 0)
                            try {
                                db.rawQuery(
                                    "SELECT word, freq, tier, norm, low FROM raw_words ORDER BY freq DESC, ord ASC",
                                    null
                                ).use { c ->
                                    while (c.moveToNext()) {
                                        if (wordCount % 2000 == 0) checkCancel(isCancelled)
                                        val w = c.getString(0)
                                        val freq = c.getInt(1).coerceIn(0, 255)
                                        val tier = c.getInt(2).coerceIn(0, 255)
                                        val norm = c.getString(3)
                                        val low = c.getString(4)

                                        val rank = wordCount++
                                        for (i in w.indices) wCh.write(code[w[i].code])
                                        wordCharPos += w.length
                                        writeIntLE(wOff, wordCharPos)
                                        fOut.write(freq)
                                        tOut.write(tier)

                                        insertRanked.bindString(1, w)
                                        insertRanked.bindLong(2, rank.toLong())
                                        insertRanked.bindLong(3, freq.toLong())
                                        insertRanked.bindLong(4, tier.toLong())
                                        insertRanked.bindString(5, norm)
                                        insertRanked.bindString(6, low)
                                        insertRanked.executeInsert()

                                        if (++rowsInTx >= TX_BATCH) {
                                            db.setTransactionSuccessful()
                                            db.endTransaction()
                                            db.beginTransactionNonExclusive()
                                            rowsInTx = 0
                                        }
                                    }
                                }
                                db.setTransactionSuccessful()
                            } finally {
                                db.endTransaction()
                                insertRanked.close()
                            }
                        }
                    }
                }
            }
            // Drop raw_words immediately to reclaim disk cache
            db.execSQL("DROP TABLE raw_words")
            db.execSQL("DROP TABLE own_candidates")
            onProgress?.invoke(0.40f)
            checkCancel(isCancelled)

            // 5. Assign unique norm IDs (0..U-1) sorted by UTF-16 code order (exact match to Char order)
            val normOffFile = newTemp("norm_off")
            val normCharsFile = newTemp("norm_chars")
            val grpStartFile = newTemp("grp_start")
            val grpIdxFile = newTemp("grp_idx")

            val insertNorm = db.compileStatement("INSERT INTO norms(norm, u) VALUES(?, ?)")
            var normCount = 0
            var normCharPos = 0
            var grpPos = 0
            val prefixCounts = HashMap<String, Int>()
            rowsInTx = 0
            db.beginTransactionNonExclusive()
            DataOutputStream(BufferedOutputStream(FileOutputStream(normOffFile), IO_BUF)).use { nOff ->
                BufferedOutputStream(FileOutputStream(normCharsFile), IO_BUF).use { nCh ->
                    DataOutputStream(BufferedOutputStream(FileOutputStream(grpStartFile), IO_BUF)).use { gStart ->
                        DataOutputStream(BufferedOutputStream(FileOutputStream(grpIdxFile), IO_BUF)).use { gIdx ->
                            writeIntLE(nOff, 0)
                            writeIntLE(gStart, 0)
                            try {
                                db.rawQuery(
                                    "SELECT norm, rank FROM words ORDER BY norm ASC, rank ASC",
                                    null
                                ).use { c ->
                                    var prevNorm: String? = null
                                    var curGroupCount = 0
                                    while (c.moveToNext()) {
                                        val norm = c.getString(0)
                                        val rank = c.getInt(1)
                                        if (prevNorm == null || norm != prevNorm) {
                                            if (prevNorm != null) {
                                                grpPos += curGroupCount
                                                writeIntLE(gStart, grpPos)
                                            }
                                            prevNorm = norm
                                            curGroupCount = 0
                                            val u = normCount++
                                            for (i in norm.indices) nCh.write(code[norm[i].code])
                                            normCharPos += norm.length
                                            writeIntLE(nOff, normCharPos)

                                            insertNorm.bindString(1, norm)
                                            insertNorm.bindLong(2, u.toLong())
                                            insertNorm.executeInsert()
                                            if (++rowsInTx >= TX_BATCH) {
                                                db.setTransactionSuccessful()
                                                db.endTransaction()
                                                db.beginTransactionNonExclusive()
                                                rowsInTx = 0
                                            }
                                        }
                                        curGroupCount++
                                        writeIntLE(gIdx, rank)
                                        val maxLen = minOf(4, norm.length)
                                        for (len in 1..maxLen) {
                                            val pref = norm.substring(0, len)
                                            prefixCounts[pref] = (prefixCounts[pref] ?: 0) + 1
                                        }
                                    }
                                    if (prevNorm != null) {
                                        grpPos += curGroupCount
                                        writeIntLE(gStart, grpPos)
                                    }
                                }
                                db.setTransactionSuccessful()
                            } finally {
                                db.endTransaction()
                                insertNorm.close()
                            }
                        }
                    }
                }
            }
            checkCancel(isCancelled)

            // 6. Write S_NORM_U (rank-ordered norm IDs)
            val normUFile = newTemp("norm_u")
            DataOutputStream(BufferedOutputStream(FileOutputStream(normUFile), IO_BUF)).use { nuOut ->
                db.rawQuery(
                    "SELECT n.u FROM words w JOIN norms n ON w.norm = n.norm ORDER BY w.rank ASC",
                    null
                ).use { c ->
                    while (c.moveToNext()) writeIntLE(nuOut, c.getInt(0))
                }
            }

            // 7. Write S_LOW_IDX (one most common rank per lowercase form, sorted)
            val lowIdxFile = newTemp("low_idx")
            var lowCount = 0
            DataOutputStream(BufferedOutputStream(FileOutputStream(lowIdxFile), IO_BUF)).use { lOut ->
                db.rawQuery(
                    "SELECT MIN(rank) FROM words GROUP BY low ORDER BY low ASC",
                    null
                ).use { c ->
                    while (c.moveToNext()) {
                        writeIntLE(lOut, c.getInt(0))
                        lowCount++
                    }
                }
            }

            // 8. Build short prefix tops (> BIG_PREFIX words) using tiny bounded heaps (<= 80 ints each)
            val bigPrefixes = prefixCounts.entries
                .filter { it.value > LexReader.BIG_PREFIX }
                .map { it.key }
                .sorted()
            prefixCounts.clear()

            val prefOffFile = newTemp("pref_off")
            val prefCharsFile = newTemp("pref_chars")
            val topStartFile = newTemp("top_start")
            val topIdxFile = newTemp("top_idx")
            var prefCount = 0
            var prefCharPos = 0
            var topPos = 0
            val heaps = HashMap<String, PriorityQueue<Int>>(bigPrefixes.size * 2)
            for (p in bigPrefixes) {
                heaps[p] = PriorityQueue(LexReader.TOP_PER_PREFIX + 2, compareByDescending { it })
            }
            if (bigPrefixes.isNotEmpty()) {
                db.rawQuery("SELECT norm, rank FROM words ORDER BY rank ASC", null).use { c ->
                    while (c.moveToNext()) {
                        val norm = c.getString(0)
                        val rank = c.getInt(1)
                        val maxLen = minOf(4, norm.length)
                        for (len in 1..maxLen) {
                            val h = heaps[norm.substring(0, len)] ?: continue
                            if (h.size < LexReader.TOP_PER_PREFIX) {
                                h.add(rank)
                            } else if (rank < (h.peek() ?: Int.MIN_VALUE)) {
                                h.poll()
                                h.add(rank)
                            }
                        }
                    }
                }
            }
            DataOutputStream(BufferedOutputStream(FileOutputStream(prefOffFile), IO_BUF)).use { pOff ->
                BufferedOutputStream(FileOutputStream(prefCharsFile), IO_BUF).use { pCh ->
                    DataOutputStream(BufferedOutputStream(FileOutputStream(topStartFile), IO_BUF)).use { tStart ->
                        DataOutputStream(BufferedOutputStream(FileOutputStream(topIdxFile), IO_BUF)).use { tIdx ->
                            writeIntLE(pOff, 0)
                            writeIntLE(tStart, 0)
                            for (p in bigPrefixes) {
                                val topList = heaps[p]!!.toIntArray().also { it.sort() }
                                for (i in p.indices) pCh.write(code[p[i].code])
                                prefCharPos += p.length
                                writeIntLE(pOff, prefCharPos)
                                for (r in topList) writeIntLE(tIdx, r)
                                topPos += topList.size
                                writeIntLE(tStart, topPos)
                                prefCount++
                            }
                        }
                    }
                }
            }
            heaps.clear()
            onProgress?.invoke(0.55f)
            checkCancel(isCancelled)

            // 9. Stream ngrams_<lang> into scratch SQLite tables (pairs & triples)
            val normCache = object : LinkedHashMap<String, Int>(1024, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > LRU_CAP
            }
            val wordCache = object : LinkedHashMap<String, Int>(1024, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean = size > LRU_CAP
            }
            fun lookupNorm(n: String): Int {
                normCache[n]?.let { return it }
                val res = db.rawQuery("SELECT u FROM norms WHERE norm = ?", arrayOf(n)).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else -1
                }
                normCache[n] = res
                return res
            }
            fun lookupWord(w: String): Int {
                wordCache[w]?.let { return it }
                val res = db.rawQuery("SELECT rank FROM words WHERE word = ?", arrayOf(w)).use { c ->
                    if (c.moveToFirst()) c.getInt(0) else -1
                }
                wordCache[w] = res
                return res
            }

            if (ngramsFile != null && ngramsFile.isFile) {
                val insPair = db.compileStatement("INSERT INTO raw_pairs(u, idx, val) VALUES(?, ?, ?)")
                val insTriple = db.compileStatement("INSERT INTO raw_triples(u1, u2, idx, val) VALUES(?, ?, ?, ?)")
                var ngLines = 0
                rowsInTx = 0
                db.beginTransactionNonExclusive()
                try {
                    openLineStream(ngramsFile).useLines { lines ->
                        for (line in lines) {
                            if (++ngLines % 4000 == 0) checkCancel(isCancelled)
                            val parts = line.split('\t')
                            when (parts.size) {
                                3 -> {
                                    val u = if (parts[0] == "^") -1 else lookupNorm(Norm.of(lang, parts[0]))
                                    if (u == -1 && parts[0] != "^") continue
                                    val idx = lookupWord(parts[1])
                                    if (idx < 0) continue
                                    val strength = (parts[2].trim().toIntOrNull() ?: 1).coerceIn(1, 255)
                                    insPair.bindLong(1, u.toLong())
                                    insPair.bindLong(2, idx.toLong())
                                    insPair.bindLong(3, strength.toLong())
                                    insPair.executeInsert()
                                    rowsInTx++
                                }
                                4 -> {
                                    val u1 = lookupNorm(Norm.of(lang, parts[0]))
                                    if (u1 < 0) continue
                                    val u2 = lookupNorm(Norm.of(lang, parts[1]))
                                    if (u2 < 0) continue
                                    val idx = lookupWord(parts[2])
                                    if (idx < 0) continue
                                    val strength = (parts[3].trim().toIntOrNull() ?: 1).coerceIn(1, 255)
                                    insTriple.bindLong(1, u1.toLong())
                                    insTriple.bindLong(2, u2.toLong())
                                    insTriple.bindLong(3, idx.toLong())
                                    insTriple.bindLong(4, strength.toLong())
                                    insTriple.executeInsert()
                                    rowsInTx++
                                }
                            }
                            if (rowsInTx >= TX_BATCH) {
                                db.setTransactionSuccessful()
                                db.endTransaction()
                                db.beginTransactionNonExclusive()
                                rowsInTx = 0
                            }
                        }
                    }
                    db.setTransactionSuccessful()
                } finally {
                    db.endTransaction()
                    insPair.close()
                    insTriple.close()
                }
            }
            normCache.clear()
            wordCache.clear()
            onProgress?.invoke(0.75f)
            checkCancel(isCancelled)

            // 10. Deduplicate pairs/triples on disk & stream binary sections
            db.execSQL("INSERT INTO pairs_dedup(u, idx, val) SELECT u, idx, MAX(val) FROM raw_pairs GROUP BY u, idx")
            db.execSQL("DROP TABLE raw_pairs")
            db.execSQL("INSERT INTO triples_dedup(u1, u2, idx, val) SELECT u1, u2, idx, MAX(val) FROM raw_triples GROUP BY u1, u2, idx")
            db.execSQL("DROP TABLE raw_triples")

            val bcUFile = newTemp("bc_u")
            val bcStartFile = newTemp("bc_start")
            val bfIdxFile = newTemp("bf_idx")
            val bfValFile = newTemp("bf_val")
            var bcCount = 0
            var bfTotal = 0
            DataOutputStream(BufferedOutputStream(FileOutputStream(bcUFile), IO_BUF)).use { bcU ->
                DataOutputStream(BufferedOutputStream(FileOutputStream(bcStartFile), IO_BUF)).use { bcS ->
                    DataOutputStream(BufferedOutputStream(FileOutputStream(bfIdxFile), IO_BUF)).use { bfI ->
                        BufferedOutputStream(FileOutputStream(bfValFile), IO_BUF).use { bfV ->
                            writeIntLE(bcS, 0)
                            var prevU = Int.MIN_VALUE
                            db.rawQuery("SELECT u, idx, val FROM pairs_dedup ORDER BY u ASC, val DESC, idx ASC", null).use { c ->
                                while (c.moveToNext()) {
                                    val u = c.getInt(0)
                                    val idx = c.getInt(1)
                                    val v = c.getInt(2)
                                    if (prevU != u) {
                                        if (prevU != Int.MIN_VALUE) writeIntLE(bcS, bfTotal)
                                        prevU = u
                                        writeIntLE(bcU, u)
                                        bcCount++
                                    }
                                    writeIntLE(bfI, idx)
                                    bfV.write(v)
                                    bfTotal++
                                }
                                if (prevU != Int.MIN_VALUE) writeIntLE(bcS, bfTotal)
                            }
                        }
                    }
                }
            }
            onProgress?.invoke(0.85f)
            checkCancel(isCancelled)

            val tcU1File = newTemp("tc_u1")
            val tcU2File = newTemp("tc_u2")
            val tcStartFile = newTemp("tc_start")
            val tfIdxFile = newTemp("tf_idx")
            val tfValFile = newTemp("tf_val")
            var tcCount = 0
            var tfTotal = 0
            DataOutputStream(BufferedOutputStream(FileOutputStream(tcU1File), IO_BUF)).use { tc1 ->
                DataOutputStream(BufferedOutputStream(FileOutputStream(tcU2File), IO_BUF)).use { tc2 ->
                    DataOutputStream(BufferedOutputStream(FileOutputStream(tcStartFile), IO_BUF)).use { tcS ->
                        DataOutputStream(BufferedOutputStream(FileOutputStream(tfIdxFile), IO_BUF)).use { tfI ->
                            BufferedOutputStream(FileOutputStream(tfValFile), IO_BUF).use { tfV ->
                                writeIntLE(tcS, 0)
                                var prev1 = Int.MIN_VALUE
                                var prev2 = Int.MIN_VALUE
                                db.rawQuery(
                                    "SELECT u1, u2, idx, val FROM triples_dedup ORDER BY u1 ASC, u2 ASC, val DESC, idx ASC",
                                    null
                                ).use { c ->
                                    while (c.moveToNext()) {
                                        val u1 = c.getInt(0)
                                        val u2 = c.getInt(1)
                                        val idx = c.getInt(2)
                                        val v = c.getInt(3)
                                        if (prev1 != u1 || prev2 != u2) {
                                            if (prev1 != Int.MIN_VALUE) writeIntLE(tcS, tfTotal)
                                            prev1 = u1
                                            prev2 = u2
                                            writeIntLE(tc1, u1)
                                            writeIntLE(tc2, u2)
                                            tcCount++
                                        }
                                        writeIntLE(tfI, idx)
                                        tfV.write(v)
                                        tfTotal++
                                    }
                                    if (prev1 != Int.MIN_VALUE) writeIntLE(tcS, tfTotal)
                                }
                            }
                        }
                    }
                }
            }
            onProgress?.invoke(0.92f)
            checkCancel(isCancelled)

            // 11. Assemble final lex_<lang>.bin directly on disk with zero large byte arrays
            val alphaBytes = ByteArray(512).also { arr ->
                val bb = ByteBuffer.wrap(arr).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until 256) bb.putChar(alpha[i])
            }
            val secOffsets = IntArray(LexReader.SECTIONS)
            var cursor = LexReader.HEADER_INTS * 4

            BufferedOutputStream(FileOutputStream(tmpOut), IO_BUF).use { out ->
                // Placeholder header
                out.write(ByteArray(LexReader.HEADER_INTS * 4))

                fun align4() {
                    while (cursor % 4 != 0) {
                        out.write(0)
                        cursor++
                    }
                }

                fun appendFile(section: Int, f: File) {
                    align4()
                    secOffsets[section] = cursor
                    cursor += copyFile(f, out).toInt()
                }

                appendFile(LexReader.S_WORD_OFF, wordOffFile)
                align4()
                secOffsets[LexReader.S_ALPHABET] = cursor
                out.write(alphaBytes)
                cursor += alphaBytes.size

                appendFile(LexReader.S_WORD_CHARS, wordCharsFile)
                appendFile(LexReader.S_FREQ, freqFile)
                appendFile(LexReader.S_TIER, tierFile)
                appendFile(LexReader.S_NORM_U, normUFile)
                appendFile(LexReader.S_NORM_OFF, normOffFile)
                appendFile(LexReader.S_NORM_CHARS, normCharsFile)
                appendFile(LexReader.S_GRP_START, grpStartFile)
                appendFile(LexReader.S_GRP_IDX, grpIdxFile)
                appendFile(LexReader.S_LOW_IDX, lowIdxFile)
                appendFile(LexReader.S_PREF_OFF, prefOffFile)
                appendFile(LexReader.S_PREF_CHARS, prefCharsFile)
                appendFile(LexReader.S_TOP_START, topStartFile)
                appendFile(LexReader.S_TOP_IDX, topIdxFile)
                appendFile(LexReader.S_BC_U, bcUFile)
                appendFile(LexReader.S_BC_START, bcStartFile)
                appendFile(LexReader.S_BF_IDX, bfIdxFile)
                appendFile(LexReader.S_BF_VAL, bfValFile)
                appendFile(LexReader.S_TC_U1, tcU1File)
                appendFile(LexReader.S_TC_U2, tcU2File)
                appendFile(LexReader.S_TC_START, tcStartFile)
                appendFile(LexReader.S_TF_IDX, tfIdxFile)
                appendFile(LexReader.S_TF_VAL, tfValFile)
                align4()
            }

            // Fill 48-int header at byte 0
            val headBytes = ByteArray(LexReader.HEADER_INTS * 4)
            val headBuf = ByteBuffer.wrap(headBytes).order(ByteOrder.LITTLE_ENDIAN)
            headBuf.putInt(0, LexReader.MAGIC)
            headBuf.putInt(4, LexReader.VERSION)
            headBuf.putInt(8, wordCount)
            headBuf.putInt(12, normCount)
            headBuf.putInt(16, lowCount)
            headBuf.putInt(20, prefCount)
            headBuf.putInt(24, bcCount)
            headBuf.putInt(28, bfTotal)
            headBuf.putInt(32, tcCount)
            headBuf.putInt(36, tfTotal)
            headBuf.putInt(40, cursor)
            for (s in 0 until LexReader.SECTIONS) {
                headBuf.putInt((16 + s) * 4, secOffsets[s])
            }
            RandomAccessFile(tmpOut, "rw").use { raf ->
                raf.seek(0)
                raf.write(headBytes)
            }

            if (!tmpOut.renameTo(outFile)) {
                outFile.delete()
                if (!tmpOut.renameTo(outFile)) {
                    tmpOut.copyTo(outFile, overwrite = true)
                    tmpOut.delete()
                }
            }
            val buildTimeMs = (System.nanoTime() - buildStart) / 1_000_000L

            val loadStart = System.nanoTime()
            val reader = LexReader.map(outFile)
            val loadTimeMs = (System.nanoTime() - loadStart) / 1_000_000L
            val heapDelta = (usedHeapBytes(rt) - heapBefore).coerceAtLeast(0L)
            onProgress?.invoke(1f)

            return LexGenBuilder.BuiltLexicon(
                lang = lang,
                outputFile = outFile,
                dictSource = dictFile.name,
                ngramsSource = ngramsFile?.name,
                ownWordCount = ownRawCount,
                wordCount = reader.size,
                normCount = reader.normCount,
                pairCount = reader.pairCount,
                tripleCount = reader.tripleCount,
                binBytes = outFile.length(),
                buildTimeMs = buildTimeMs,
                loadTimeMs = loadTimeMs,
                heapDeltaBytes = heapDelta
            )
        } catch (t: Throwable) {
            tmpOut.delete()
            throw t
        } finally {
            runCatching { db.close() }
            dbFile.delete()
            for (tf in tempFiles) tf.delete()
        }
    }

    private fun createSchema(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE raw_words(word TEXT PRIMARY KEY, freq INTEGER NOT NULL, tier INTEGER NOT NULL, norm TEXT NOT NULL, low TEXT NOT NULL, ord INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE own_candidates(word TEXT PRIMARY KEY, freq INTEGER NOT NULL, ord INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE words(word TEXT PRIMARY KEY, rank INTEGER NOT NULL, freq INTEGER NOT NULL, tier INTEGER NOT NULL, norm TEXT NOT NULL, low TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_words_norm_rank ON words(norm, rank)")
        db.execSQL("CREATE INDEX idx_words_low_rank ON words(low, rank)")
        db.execSQL("CREATE INDEX idx_words_rank ON words(rank)")
        db.execSQL("CREATE TABLE norms(norm TEXT PRIMARY KEY, u INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE raw_pairs(u INTEGER NOT NULL, idx INTEGER NOT NULL, val INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE pairs_dedup(u INTEGER NOT NULL, idx INTEGER NOT NULL, val INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE raw_triples(u1 INTEGER NOT NULL, u2 INTEGER NOT NULL, idx INTEGER NOT NULL, val INTEGER NOT NULL)")
        db.execSQL("CREATE TABLE triples_dedup(u1 INTEGER NOT NULL, u2 INTEGER NOT NULL, idx INTEGER NOT NULL, val INTEGER NOT NULL)")
    }

    private fun openLineStream(file: File) =
        (if (file.name.endsWith(".gz")) GZIPInputStream(FileInputStream(file), IO_BUF) else FileInputStream(file))
            .buffered(IO_BUF)
            .reader(Charsets.UTF_8)
            .buffered(IO_BUF)

    private fun markAlphabet(present: BooleanArray, word: String, low: String, norm: String) {
        for (i in word.indices) present[word[i].code] = true
        for (i in low.indices) present[low[i].code] = true
        for (i in norm.indices) present[norm[i].code] = true
    }

    private fun lowKey(w: String) = String(CharArray(w.length) { Character.toLowerCase(w[it]) })

    private fun writeIntLE(out: DataOutputStream, v: Int) {
        out.write(v and 0xFF)
        out.write((v ushr 8) and 0xFF)
        out.write((v ushr 16) and 0xFF)
        out.write((v ushr 24) and 0xFF)
    }

    private fun copyFile(src: File, dst: BufferedOutputStream): Long {
        if (!src.isFile || src.length() == 0L) return 0L
        val buf = ByteArray(IO_BUF)
        var total = 0L
        FileInputStream(src).use { input ->
            while (true) {
                val r = input.read(buf)
                if (r <= 0) break
                dst.write(buf, 0, r)
                total += r
            }
        }
        return total
    }

    private fun checkCancel(isCancelled: () -> Boolean) {
        if (isCancelled()) throw CancelledException()
    }

    private fun usedHeapBytes(rt: Runtime): Long = rt.totalMemory() - rt.freeMemory()
}
