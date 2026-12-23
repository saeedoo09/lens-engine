package com.example.engine.port

import com.example.engine.lens.Norm
import java.io.File
import java.io.InputStream

/**
 * Separate read-only trained overlay matching the approved Stage 3 contract:
 * - trained_{lang}.tsv loads into a separate [trainedWords] map (never into `learned`).
 * - seed_{lang}.tsv holds hand-picked + trained bigrams (3-col) and trigrams (4-col) with
 *   normalized context keys, merged by maxOf(a, b) just like Lens Dictionary.loadUser().
 */
class TrainedLexiconStore(
    val lang: String,
    val trainedWords: Map<String, Int> = emptyMap(),
    val seedBigrams: Map<String, Map<String, Int>> = emptyMap(),
    val seedTrigrams: Map<String, Map<String, Int>> = emptyMap(),
    val seedWords: Set<String> = emptySet()
) {
    val wordCount: Int get() = trainedWords.size
    val bigramCount: Int get() = seedBigrams.values.sumOf { it.size }
    val trigramCount: Int get() = seedTrigrams.values.sumOf { it.size }

    data class SeedData(
        val bigrams: Map<String, Map<String, Int>> = emptyMap(),
        val trigrams: Map<String, Map<String, Int>> = emptyMap(),
        val words: Set<String> = emptySet(),
        val rawBigramKeys: Set<Pair<String, String>> = emptySet(),
        val rawTrigramKeys: Set<Triple<String, String, String>> = emptySet(),
        val normBigramKeys: Set<Pair<String, String>> = emptySet(),
        val normTrigramKeys: Set<Triple<String, String, String>> = emptySet()
    )

    companion object {
        const val START = "^"

        /** Loads both trained_{lang}.tsv and seed_{lang}.tsv from [dir] (missing files yield empty maps). */
        fun loadFromDir(lang: String, dir: File): TrainedLexiconStore {
            val trainedFile = File(dir, "trained_$lang.tsv")
            val seedFile = File(dir, "seed_$lang.tsv")
            val words = if (trainedFile.isFile) loadTrainedWordsTsv(trainedFile) else emptyMap()
            val seed = if (seedFile.isFile) loadSeedTsv(lang, seedFile) else SeedData()
            return TrainedLexiconStore(
                lang = lang,
                trainedWords = words,
                seedBigrams = seed.bigrams,
                seedTrigrams = seed.trigrams,
                seedWords = seed.words
            )
        }

        /**
         * Loads trained output from [dir], falling back to [fallbackSeed] for seed n-grams whenever
         * `seed_{lang}.tsv` has not been trained for [lang] yet (prevents Before vs empty-After bias).
         */
        fun loadFromDirWithFallback(lang: String, dir: File, fallbackSeed: SeedData): TrainedLexiconStore {
            val trainedFile = File(dir, "trained_$lang.tsv")
            val seedFile = File(dir, "seed_$lang.tsv")
            val words = if (trainedFile.isFile) loadTrainedWordsTsv(trainedFile) else emptyMap()
            val seed = if (seedFile.isFile) loadSeedTsv(lang, seedFile) else fallbackSeed
            return TrainedLexiconStore(
                lang = lang,
                trainedWords = words,
                seedBigrams = seed.bigrams,
                seedTrigrams = seed.trigrams,
                seedWords = seed.words
            )
        }

        fun loadTrainedWordsTsv(file: File): Map<String, Int> =
            file.inputStream().use { loadTrainedWordsTsv(it) }

        fun loadTrainedWordsTsv(input: InputStream): Map<String, Int> {
            val out = HashMap<String, Int>()
            input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val line = raw.removePrefix("\uFEFF")
                    if (line.isBlank()) continue
                    val p = line.split('\t')
                    if (p.size == 2 && p[0].isNotBlank()) {
                        val c = p[1].toIntOrNull() ?: 1
                        out[p[0]] = maxOf(out[p[0]] ?: 0, c)
                    }
                }
            }
            return out
        }

        fun loadSeedTsv(lang: String, file: File): SeedData =
            file.inputStream().use { loadSeedTsv(lang, it) }

        fun loadSeedTsv(lang: String, input: InputStream): SeedData {
            val bigrams = HashMap<String, HashMap<String, Int>>()
            val trigrams = HashMap<String, HashMap<String, Int>>()
            val words = HashSet<String>()
            val rawBi = HashSet<Pair<String, String>>()
            val rawTri = HashSet<Triple<String, String, String>>()
            val normBi = HashSet<Pair<String, String>>()
            val normTri = HashSet<Triple<String, String, String>>()
            input.bufferedReader(Charsets.UTF_8).useLines { lines ->
                for (raw in lines) {
                    val line = raw.removePrefix("\uFEFF")
                    if (line.isBlank()) continue
                    val p = line.split('\t')
                    if (p.size == 3) {
                        val c = p[2].toIntOrNull() ?: 1
                        val a0 = Norm.of(lang, p[0])
                        val b0 = Norm.of(lang, p[1])
                        val ck = if (p[0] == START) START else a0
                        bigrams.getOrPut(ck) { HashMap() }.merge(p[1], c) { a, b -> maxOf(a, b) }
                        if (a0 != START) words += a0
                        words += b0
                        rawBi += p[0] to p[1]
                        normBi += ck to b0
                    } else if (p.size == 4) {
                        val c = p[3].toIntOrNull() ?: 1
                        val a0 = Norm.of(lang, p[0])
                        val b0 = Norm.of(lang, p[1])
                        val c0 = Norm.of(lang, p[2])
                        val k = "$a0 $b0"
                        trigrams.getOrPut(k) { HashMap() }.merge(p[2], c) { a, b -> maxOf(a, b) }
                        rawTri += Triple(p[0], p[1], p[2])
                        normTri += Triple(a0, b0, c0)
                    }
                }
            }
            return SeedData(
                bigrams = bigrams,
                trigrams = trigrams,
                words = words,
                rawBigramKeys = rawBi,
                rawTrigramKeys = rawTri,
                normBigramKeys = normBi,
                normTrigramKeys = normTri
            )
        }

        /** Sanitizes any token written to TSV files so tabs, newlines, separators, and control chars never leak. */
        fun isSafeTsvToken(s: String): Boolean =
            s.isNotEmpty() && s.none { it == '\t' || it == '\n' || it == '\r' || it == '\u0001' || it.code < 0x20 || it.code == 0x7F }
    }
}
