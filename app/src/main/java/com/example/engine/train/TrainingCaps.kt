package com.example.engine.train

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Single shared source of truth for preview counts, training caps, and export scaling rules.
 * Matches the user's approved configuration for Lens Engine Trainer.
 *
 * Caps apply to NEW entries added by a training run, not to the total file size, because the
 * original seed file is preserved verbatim and may already be larger than the cap.
 */
object TrainingCaps {
    const val MIN_WORD_COUNT = 5
    const val MAX_TRAINED_WORDS = 10_000
    const val TRAINED_WORD_MIN_SCALED = 2
    const val TRAINED_WORD_MAX_SCALED = 4

    const val MIN_NGRAM_COUNT = 3
    const val MAX_BIGRAMS = 30_000
    const val MAX_TRIGRAMS = 20_000
    const val NGRAM_MIN_SCALED = 1
    const val NGRAM_MAX_SCALED = 12

    data class NgramRange(val min: Int, val max: Int, val source: String) {
        fun contains(count: Int): Boolean = count in min..max
    }

    val DEFAULT_NGRAM_RANGE = NgramRange(NGRAM_MIN_SCALED, NGRAM_MAX_SCALED, "default")

    fun scaleWordCount(rawCount: Int, maxRaw: Int): Int =
        logScale(rawCount, MIN_WORD_COUNT, maxRaw, TRAINED_WORD_MIN_SCALED, TRAINED_WORD_MAX_SCALED)

    fun scaleNgramCount(rawCount: Int, maxRaw: Int, range: NgramRange = DEFAULT_NGRAM_RANGE): Int =
        logScale(rawCount, MIN_NGRAM_COUNT, maxRaw, range.min, range.max)

    /**
     * New n-gram counts are scaled relative to the existing seed distribution of the same
     * language and n-gram type. The 90th percentile is used as the top anchor so an outlier
     * seed count cannot make new entries overpower the hand-curated seed. When the seed has no
     * n-grams of that type we fall back to the approved 1..12 default range.
     */
    fun seedRelativeNgramRange(existingCounts: List<Int>): NgramRange {
        val counts = existingCounts.filter { it > 0 }.sorted()
        if (counts.isEmpty()) return DEFAULT_NGRAM_RANGE
        val min = counts.first().coerceAtLeast(1)
        val p90Index = ((counts.size - 1) * 0.90).roundToInt().coerceIn(0, counts.lastIndex)
        val max = counts[p90Index].coerceAtLeast(min)
        return NgramRange(min, max, "seed")
    }

    /** Extracts the count column of 3-column bigram lines from original seed lines. */
    fun extractBigramCounts(lines: List<String>): List<Int> =
        lines.mapNotNull { line ->
            val p = line.removePrefix("\uFEFF").trimEnd('\r').split('\t')
            if (p.size == 3) p[2].toIntOrNull() else null
        }

    /** Extracts the count column of 4-column trigram lines from original seed lines. */
    fun extractTrigramCounts(lines: List<String>): List<Int> =
        lines.mapNotNull { line ->
            val p = line.removePrefix("\uFEFF").trimEnd('\r').split('\t')
            if (p.size == 4) p[3].toIntOrNull() else null
        }

    private fun logScale(raw: Int, minRaw: Int, maxRaw: Int, outMin: Int, outMax: Int): Int {
        if (outMax <= outMin) return outMin
        if (raw <= minRaw || maxRaw <= minRaw) return outMin
        val clamped = raw.coerceAtMost(maxRaw)
        val lo = ln(minRaw.toDouble() + 1.0)
        val hi = ln(maxRaw.toDouble() + 1.0)
        val cur = ln(clamped.toDouble() + 1.0)
        val ratio = ((cur - lo) / (hi - lo)).coerceIn(0.0, 1.0)
        return (outMin + ratio * (outMax - outMin)).roundToInt().coerceIn(outMin, outMax)
    }
}
