package com.example.engine.train

import com.example.data.HoldoutSampleEntity
import com.example.data.TrainerDatabase
import com.example.data.TrainingHistoryEntity
import com.example.engine.lens.LexBuilder
import com.example.engine.lens.LexReader
import com.example.engine.port.EnginePort
import com.example.engine.port.TrainedLexiconStore
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Executes Dry Run and Real training against the approved Stage 3 contract:
 * - Uses [TrainingCaps] strictly: 10k trained words (min 5, scaled 2..4), 30k bigrams & 20k trigrams
 *   (min 3, log-scaled 1..12).
 * - Preserves existing project seed_{lang}.tsv lines and counts verbatim; appends only new n-grams.
 * - Dry Run touches zero files in [activeOutDir] and creates zero backups.
 * - Real Run snapshots [activeOutDir] with SHA-256 verification before atomic writes.
 * - Measures real TSV load-time (ms), memory impact (bytes), and Before/After holdout top-1/top-3 hits.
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
        val evalAfter: EnginePort.EvalResult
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
        val totalLoadMs: Long,
        val totalHeapDeltaBytes: Long,
        val perLang: List<LangSummary>,
        val cancelled: Boolean = false
    )

    suspend fun run(
        dryRun: Boolean,
        isCancelled: () -> Boolean = { false },
        onProgress: ((pct: Int, detail: String) -> Unit)? = null
    ): TrainingResult {
        val dao = database.dao()
        val langs = dao.activeLangs().ifEmpty { projectSeedFiles.keys.sorted() }
        val holdoutAll = dao.getHoldoutSamples(limit = 5_000)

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
        var totalLoadMs = 0L
        var totalHeapDelta = 0L

        for ((idx, lang) in langs.withIndex()) {
            if (isCancelled()) return cancelledResult(dryRun, dateLabel)
            onProgress?.invoke(10 + (idx * 65 / maxOf(langs.size, 1)), lang.uppercase(Locale.US))

            val topWords = dao.getTopWords(lang, TrainingCaps.MIN_WORD_COUNT, TrainingCaps.MAX_TRAINED_WORDS)
                .filter { TrainedLexiconStore.isSafeTsvToken(it.word) }
            val topBigrams = dao.getTopBigrams(lang, TrainingCaps.MIN_NGRAM_COUNT, TrainingCaps.MAX_BIGRAMS)
                .filter { TrainedLexiconStore.isSafeTsvToken(it.prev) && TrainedLexiconStore.isSafeTsvToken(it.next) }
            val topTrigrams = dao.getTopTrigrams(lang, TrainingCaps.MIN_NGRAM_COUNT, TrainingCaps.MAX_TRIGRAMS)
                .filter {
                    TrainedLexiconStore.isSafeTsvToken(it.prev2) &&
                        TrainedLexiconStore.isSafeTsvToken(it.prev) &&
                        TrainedLexiconStore.isSafeTsvToken(it.next)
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

            // Preserve original seed_{lang}.tsv lines and counts VERBATIM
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
            val origSeedData = if (origSeedFile != null) {
                TrainedLexiconStore.loadSeedTsv(lang, origSeedFile)
            } else {
                TrainedLexiconStore.SeedData()
            }

            val newSeedLines = ArrayList<String>()
            var biAdded = 0
            for (bg in topBigrams) {
                if ((bg.prev to bg.next) in origSeedData.rawBigramKeys) continue
                val scaled = TrainingCaps.scaleNgramCount(bg.count, maxBiRaw)
                newSeedLines += "${bg.prev}\t${bg.next}\t$scaled"
                biAdded++
            }
            var triAdded = 0
            for (tg in topTrigrams) {
                if (Triple(tg.prev2, tg.prev, tg.next) in origSeedData.rawTrigramKeys) continue
                val scaled = TrainingCaps.scaleNgramCount(tg.count, maxTriRaw)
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

            // Honest Before (baseline lex + original seed) vs After (lex + trained + merged seed)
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
            val langHoldout: List<HoldoutSampleEntity> = holdoutAll.filter { it.lang == lang }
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
                evalAfter = evalAfter
            )
        }

        if (isCancelled()) return cancelledResult(dryRun, dateLabel)

        var backupId: String? = null
        if (!dryRun) {
            onProgress?.invoke(82, "backup")
            activeOutDir.mkdirs()
            val backupNames = stagedFiles.keys.filter { File(activeOutDir, it).isFile }
            if (backupNames.isNotEmpty()) {
                backupId = backupManager.createBackup(backupNames, note = "pre-training $dateLabel").id
            } else {
                // Record empty snapshot so UI knows training created baseline cleanly
                backupId = backupManager.createBackup(emptyList(), note = "baseline $dateLabel").id
            }
            onProgress?.invoke(90, "writing")
            for ((name, text) in stagedFiles) {
                writeAtomic(File(activeOutDir, name), text)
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
            totalLoadMs = totalLoadMs,
            totalHeapDeltaBytes = totalHeapDelta,
            perLang = perLang
        )
    }

    private fun cancelledResult(dryRun: Boolean, dateLabel: String) = TrainingResult(
        dryRun = dryRun,
        dateLabel = dateLabel,
        wordsAdded = 0,
        bigramsAdded = 0,
        trigramsAdded = 0,
        backupId = null,
        totalEvalBefore = EnginePort.EvalResult(0, 0, 0),
        totalEvalAfter = EnginePort.EvalResult(0, 0, 0),
        totalLoadMs = 0L,
        totalHeapDeltaBytes = 0L,
        perLang = emptyList(),
        cancelled = true
    )

    private fun writeAtomic(target: File, text: String) {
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
