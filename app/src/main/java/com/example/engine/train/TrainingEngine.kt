package com.example.engine.train

import com.example.data.HoldoutSampleEntity
import com.example.data.TrainerDatabase
import com.example.data.TrainingHistoryEntity
import com.example.engine.lens.LexBuilder
import com.example.engine.lens.LexReader
import com.example.engine.lens.Norm
import com.example.engine.port.EnginePort
import com.example.engine.port.TrainedLexiconStore
import com.example.engine.processing.SystemMessageFilter
import com.example.engine.processing.TextProcessor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes Dry Run and Real training against the approved Stage 3 contract:
 * - Uses [TrainingCaps] as NEW-entry per-language caps: up to 10k NEW trained words (min 5, scaled 2..4)
 *   and up to 30k NEW bigrams / 20k NEW trigrams (min 3), independent of how many lines the original
 *   seed already contains.
 * - Preserves existing project seed_{lang}.tsv lines and counts verbatim and skips duplicates.
 * - New n-gram counts are scaled relative to the existing seed distribution of the same language and
 *   n-gram type instead of the tiny default 1..12 range.
 * - Only script-pure, non-entity, non-system-message tokens can enter output files.
 * - Dry Run touches zero files in [activeOutDir] and creates zero backups.
 * - Real Run snapshots the ENTIRE [activeOutDir] with SHA-256 verification, writes ALL new files
 *   into a staging directory, and swaps staged -> live with automatic rollback on failure.
 * - Evaluates per-language holdout fairly (all rows up to 10k, evenly strided above 10k).
 */
class TrainingEngine(
    private val database: TrainerDatabase,
    private val lexDir: File,
    private val projectSeedFiles: Map<String, File>,
    private val activeOutDir: File,
    private val backupManager: BackupManager
) {
    data class LangSummary(
        val lang: String,
        val trainedWords: Int,
        val originalSeedLines: Int,
        val bigramsAdded: Int,
        val trigramsAdded: Int,
        val trainedBytes: Long,
        val seedBytes: Long,
        val loadMs: Long,
        val heapDeltaBytes: Long,
        val evalBefore: EnginePort.EvalResult,
        val evalAfter: EnginePort.EvalResult,
        val holdoutTotalForLang: Int
    )

    data class TrainingResult(
        val dryRun: Boolean,
        val dateLabel: String,
        val wordsAdded: Int,
        val bigramsAdded: Int,
        val trigramsAdded: Int,
        val backupId: String?,
        val totalEvalBefore: EnginePort.EvalResult,
        val totalEvalAfter: EnginePort.EvalResult,
        val totalHoldoutAvailable: Int,
        val totalLoadMs: Long,
        val totalHeapDeltaBytes: Long,
        val perLang: List<LangSummary>,
        val originalSeedLines: Map<String, List<String>> = emptyMap(),
        val cancelled: Boolean = false
    )

    companion object {
        const val EVAL_LIMIT_PER_LANG = 5_000

        /** Fetches all holdout rows when <= limit, or a deterministic evenly strided sample across the full range. */
        suspend fun loadFairHoldoutForLang(
            dao: com.example.data.TrainerDao,
            lang: String,
            limit: Int = EVAL_LIMIT_PER_LANG
        ): Pair<List<HoldoutSampleEntity>, Int> {
            val total = dao.countHoldoutByLang(lang)
            if (total == 0) return emptyList<HoldoutSampleEntity>() to 0
            val rows = if (total <= limit) {
                dao.getHoldoutByLang(lang, limit)
            } else {
                val stride = ((total + limit - 1) / limit).coerceAtLeast(2)
                dao.getHoldoutByLangStrided(lang, stride, limit)
            }
            return rows to total
        }
    }

    suspend fun run(
        dryRun: Boolean,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, detail: String) -> Unit)? = null
    ): TrainingResult {
        val dao = database.dao()
        val langs = dao.activeLangs().ifEmpty { projectSeedFiles.keys.sorted() }

        val dateLabel = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date())
        val perLang = ArrayList<LangSummary>(langs.size)
        val stagedFiles = LinkedHashMap<String, String>()

        var totalWords = 0
        var totalBi = 0
        var totalTri = 0
        var beforeTotal = 0
        var beforeTop1 = 0
        var beforeTop3 = 0
        var afterTotal = 0
        var afterTop1 = 0
        var afterTop3 = 0
        var totalHoldoutAvailable = 0
        var totalLoadMs = 0L
        var totalHeapDelta = 0L

        val originalSeedLines = LinkedHashMap<String, List<String>>()

        for ((idx, lang) in langs.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (isCancelled()) return cancelledResult(dryRun, dateLabel)
            onProgress?.invoke(10 + (idx * 65 / maxOf(langs.size, 1)), lang.uppercase(Locale.US))

            // Read original project seed first: its line count informs how many raw DB rows we must
            // inspect to fill the NEW-entry cap, and its count distribution anchors n-gram scaling.
            val origSeedFile = projectSeedFiles[lang]?.takeIf { it.isFile }
            val origSeedText = origSeedFile?.readText(Charsets.UTF_8).orEmpty()
            val origSeedLines = if (origSeedText.isBlank()) {
                emptyList()
            } else {
                origSeedText.lineSequence()
                    .map { it.removePrefix("\uFEFF").trimEnd('\r') }
                    .filter { it.isNotBlank() }
                    .toList()
            }
            originalSeedLines[lang] = origSeedLines
            val origSeedData = if (origSeedFile != null) {
                TrainedLexiconStore.loadSeedTsv(lang, origSeedFile)
            } else {
                TrainedLexiconStore.SeedData()
            }
            val existingBiCount = origSeedData.rawBigramKeys.size
            val existingTriCount = origSeedData.rawTrigramKeys.size

            // New-entry caps are independent of existing seed size. Fetch enough raw rows so seed
            // duplicates / filtered artifacts cannot starve the budget before it is filled.
            val wordQueryLimit = TrainingCaps.MAX_TRAINED_WORDS * 3
            val biQueryLimit = existingBiCount + TrainingCaps.MAX_BIGRAMS + 20_000
            val triQueryLimit = existingTriCount + TrainingCaps.MAX_TRIGRAMS + 20_000

            val topWords = dao.getTopWords(lang, TrainingCaps.MIN_WORD_COUNT, wordQueryLimit)
                .filter { isCleanWordToken(lang, it.word) }
                .take(TrainingCaps.MAX_TRAINED_WORDS)
            val topBigrams = dao.getTopBigrams(lang, TrainingCaps.MIN_NGRAM_COUNT, biQueryLimit)
                .filter {
                    isCleanContextToken(lang, it.prev, allowStart = true) &&
                        isCleanWordToken(lang, it.next) &&
                        !SystemMessageFilter.isSystemTrainedTokens(lang, listOf(it.prev, it.next))
                }
            val topTrigrams = dao.getTopTrigrams(lang, TrainingCaps.MIN_NGRAM_COUNT, triQueryLimit)
                .filter {
                    isCleanContextToken(lang, it.prev2, allowStart = true) &&
                        isCleanContextToken(lang, it.prev, allowStart = true) &&
                        isCleanWordToken(lang, it.next) &&
                        !SystemMessageFilter.isSystemTrainedTokens(lang, listOf(it.prev2, it.prev, it.next))
                }

            val maxWordRaw = topWords.maxOfOrNull { it.count } ?: TrainingCaps.MIN_WORD_COUNT
            val maxBiRaw = topBigrams.maxOfOrNull { it.count } ?: TrainingCaps.MIN_NGRAM_COUNT
            val maxTriRaw = topTrigrams.maxOfOrNull { it.count } ?: TrainingCaps.MIN_NGRAM_COUNT

            // Build trained_{lang}.tsv (separate trained store, scaled 2..4)
            val trainedLines = topWords.map { row ->
                val scaled = TrainingCaps.scaleWordCount(row.count, maxWordRaw)
                "${row.word}\t$scaled"
            }
            val trainedText = if (trainedLines.isEmpty()) "" else trainedLines.joinToString("\n") + "\n"

            // Existing project seed lines and counts are preserved verbatim; caps apply to NEW lines.
            val biRange = TrainingCaps.seedRelativeNgramRange(TrainingCaps.extractBigramCounts(origSeedLines))
            val triRange = TrainingCaps.seedRelativeNgramRange(TrainingCaps.extractTrigramCounts(origSeedLines))

            val seenNormBi = HashSet(origSeedData.normBigramKeys)
            val seenNormTri = HashSet(origSeedData.normTrigramKeys)

            val newSeedLines = ArrayList<String>()
            var biAdded = 0
            for (bg in topBigrams) {
                if (biAdded >= TrainingCaps.MAX_BIGRAMS) break
                val prevNorm = if (bg.prev == TrainedLexiconStore.START) TrainedLexiconStore.START else Norm.of(lang, bg.prev)
                val nextNorm = Norm.of(lang, bg.next)
                if ((bg.prev to bg.next) in origSeedData.rawBigramKeys) continue
                if (!seenNormBi.add(prevNorm to nextNorm)) continue
                val scaled = TrainingCaps.scaleNgramCount(bg.count, maxBiRaw, biRange)
                newSeedLines += "${bg.prev}\t${bg.next}\t$scaled"
                biAdded++
            }
            var triAdded = 0
            for (tg in topTrigrams) {
                if (triAdded >= TrainingCaps.MAX_TRIGRAMS) break
                val p2Norm = Norm.of(lang, tg.prev2)
                val p1Norm = Norm.of(lang, tg.prev)
                val nNorm = Norm.of(lang, tg.next)
                if (Triple(tg.prev2, tg.prev, tg.next) in origSeedData.rawTrigramKeys) continue
                if (!seenNormTri.add(Triple(p2Norm, p1Norm, nNorm))) continue
                val scaled = TrainingCaps.scaleNgramCount(tg.count, maxTriRaw, triRange)
                newSeedLines += "${tg.prev2}\t${tg.prev}\t${tg.next}\t$scaled"
                triAdded++
            }

            val mergedSeedText = buildString {
                for (l in origSeedLines) append(l).append('\n')
                for (l in newSeedLines) append(l).append('\n')
            }

            val trainedBytes = trainedText.toByteArray(Charsets.UTF_8).size.toLong()
            val seedBytes = mergedSeedText.toByteArray(Charsets.UTF_8).size.toLong()

            // Measure real TSV load-time and approximate heap footprint
            val rt = Runtime.getRuntime()
            val memBefore = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            val t0 = System.nanoTime()
            val mergedSeedData = TrainedLexiconStore.loadSeedTsv(lang, mergedSeedText.byteInputStream(Charsets.UTF_8))
            val afterOverlay = TrainedLexiconStore(
                lang = lang,
                trainedWords = TrainedLexiconStore.loadTrainedWordsTsv(trainedText.byteInputStream(Charsets.UTF_8)),
                seedBigrams = mergedSeedData.bigrams,
                seedTrigrams = mergedSeedData.trigrams,
                seedWords = mergedSeedData.words
            )
            val loadMs = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(0L)
            val memAfter = (rt.totalMemory() - rt.freeMemory()).coerceAtLeast(0L)
            val heapDelta = (memAfter - memBefore).coerceAtLeast(0L)

            // Fair per-language Before vs After holdout evaluation (R3)
            val (langHoldout, langHoldoutTotal) = loadFairHoldoutForLang(dao, lang)
            val lexFile = File(lexDir, "lex_$lang.bin")
            val lex = if (lexFile.isFile) {
                LexReader.map(lexFile)
            } else {
                LexReader(ByteBuffer.wrap(LexBuilder(lang).build()))
            }
            val beforeOverlay = TrainedLexiconStore(
                lang = lang,
                seedBigrams = origSeedData.bigrams,
                seedTrigrams = origSeedData.trigrams,
                seedWords = origSeedData.words
            )
            val evalBefore = EnginePort(lang, lex, beforeOverlay).evaluate(langHoldout)
            val evalAfter = EnginePort(lang, lex, afterOverlay).evaluate(langHoldout)

            stagedFiles["trained_$lang.tsv"] = trainedText
            stagedFiles["seed_$lang.tsv"] = mergedSeedText

            totalWords += trainedLines.size
            totalBi += biAdded
            totalTri += triAdded
            beforeTotal += evalBefore.total
            beforeTop1 += evalBefore.top1Hits
            beforeTop3 += evalBefore.top3Hits
            afterTotal += evalAfter.total
            afterTop1 += evalAfter.top1Hits
            afterTop3 += evalAfter.top3Hits
            totalHoldoutAvailable += langHoldoutTotal
            totalLoadMs += loadMs
            totalHeapDelta += heapDelta

            perLang += LangSummary(
                lang = lang,
                trainedWords = trainedLines.size,
                originalSeedLines = origSeedLines.size,
                bigramsAdded = biAdded,
                trigramsAdded = triAdded,
                trainedBytes = trainedBytes,
                seedBytes = seedBytes,
                loadMs = loadMs,
                heapDeltaBytes = heapDelta,
                evalBefore = evalBefore,
                evalAfter = evalAfter,
                holdoutTotalForLang = langHoldoutTotal
            )
        }

        currentCoroutineContext().ensureActive()
        if (isCancelled()) return cancelledResult(dryRun, dateLabel)

        var backupId: String? = null
        if (!dryRun) {
            onProgress?.invoke(82, "backup")
            activeOutDir.mkdirs()
            // R8: snapshot ALL existing files in activeOutDir so restore never drops unrelated languages
            backupId = backupManager.createBackupAll(note = "pre-training $dateLabel").id

            onProgress?.invoke(90, "writing")
            // R1: stage the entire next activeOutDir (preserving untouched languages), then swap with rollback
            val stageDir = File(activeOutDir.parentFile, "${activeOutDir.name}_stage")
            val oldDir = File(activeOutDir.parentFile, "${activeOutDir.name}_old")
            stageDir.deleteRecursively()
            oldDir.deleteRecursively()
            try {
                if (activeOutDir.isDirectory) {
                    activeOutDir.copyRecursively(stageDir, overwrite = true)
                } else {
                    stageDir.mkdirs()
                }
                for ((name, text) in stagedFiles) {
                    currentCoroutineContext().ensureActive()
                    if (isCancelled()) throw CancelledTrainingException()
                    writeAtomic(File(stageDir, name), text)
                }
                val hadLive = activeOutDir.exists()
                if (hadLive && !activeOutDir.renameTo(oldDir)) {
                    throw IOException("Could not rotate existing trained output directory")
                }
                if (!stageDir.renameTo(activeOutDir)) {
                    val copied = runCatching { stageDir.copyRecursively(activeOutDir, overwrite = true) }.getOrDefault(false)
                    if (!copied) {
                        activeOutDir.deleteRecursively()
                        if (hadLive && oldDir.exists()) oldDir.renameTo(activeOutDir)
                        throw IOException("Could not swap staged trained output into place")
                    }
                    stageDir.deleteRecursively()
                }
                oldDir.deleteRecursively()
            } catch (_: CancelledTrainingException) {
                stageDir.deleteRecursively()
                oldDir.deleteRecursively()
                return cancelledResult(dryRun, dateLabel)
            } catch (t: Throwable) {
                stageDir.deleteRecursively()
                if (oldDir.exists() && !activeOutDir.exists()) {
                    oldDir.renameTo(activeOutDir)
                }
                throw t
            }
        }

        val totalEvalBefore = EnginePort.EvalResult(beforeTotal, beforeTop1, beforeTop3)
        val totalEvalAfter = EnginePort.EvalResult(afterTotal, afterTop1, afterTop3)
        val resultCode = if (dryRun) "dry_ok" else "saved"

        dao.insertHistory(
            TrainingHistoryEntity(
                dateLabel = dateLabel,
                mode = if (dryRun) "dry" else "real",
                wordsAdded = totalWords,
                bigramsAdded = totalBi,
                trigramsAdded = totalTri,
                resultCode = resultCode
            )
        )
        onProgress?.invoke(100, "done")

        return TrainingResult(
            dryRun = dryRun,
            dateLabel = dateLabel,
            wordsAdded = totalWords,
            bigramsAdded = totalBi,
            trigramsAdded = totalTri,
            backupId = backupId,
            totalEvalBefore = totalEvalBefore,
            totalEvalAfter = totalEvalAfter,
            totalHoldoutAvailable = totalHoldoutAvailable,
            totalLoadMs = totalLoadMs,
            totalHeapDeltaBytes = totalHeapDelta,
            perLang = perLang,
            originalSeedLines = originalSeedLines
        )
    }

    private class CancelledTrainingException : Exception()

    private fun cancelledResult(dryRun: Boolean, dateLabel: String) = TrainingResult(
        dryRun = dryRun,
        dateLabel = dateLabel,
        wordsAdded = 0,
        bigramsAdded = 0,
        trigramsAdded = 0,
        backupId = null,
        totalEvalBefore = EnginePort.EvalResult(0, 0, 0),
        totalEvalAfter = EnginePort.EvalResult(0, 0, 0),
        totalHoldoutAvailable = 0,
        totalLoadMs = 0L,
        totalHeapDeltaBytes = 0L,
        perLang = emptyList(),
        cancelled = true
    )

    private fun isCleanWordToken(lang: String, token: String): Boolean =
        TrainedLexiconStore.isSafeTsvToken(token) &&
            TextProcessor.isValidWord(token) &&
            !TextProcessor.isHtmlEntityArtifactToken(token) &&
            SystemMessageFilter.isSystemMessage(token).not() &&
            TextProcessor.isWordInLangScript(lang, token)

    private fun isCleanContextToken(lang: String, token: String, allowStart: Boolean): Boolean =
        if (allowStart && token == TrainedLexiconStore.START) {
            true
        } else {
            isCleanWordToken(lang, token)
        }

    private fun writeAtomic(target: File, text: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.writeText(text, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.delete()
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        }
    }
}
