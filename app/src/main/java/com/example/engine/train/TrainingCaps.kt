package com.example.engine.train

import kotlin.math.ln
import kotlin.math.roundToInt

/**
 * Single shared source of truth for preview counts, training caps, and export scaling rules.
 * Matches the user's approved configuration for Lens Engine Trainer.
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

    fun scaleWordCount(rawCount: Int, maxRaw: Int): Int =
        logScale(rawCount, MIN_WORD_COUNT, maxRaw, TRAINED_WORD_MIN_SCALED, TRAINED_WORD_MAX_SCALED)

    fun scaleNgramCount(rawCount: Int, maxRaw: Int): Int =
        logScale(rawCount, MIN_NGRAM_COUNT, maxRaw, NGRAM_MIN_SCALED, NGRAM_MAX_SCALED)

    private fun logScale(raw: Int, minRaw: Int, maxRaw: Int, outMin: Int, outMax: Int): Int {
        if (raw <= minRaw || maxRaw <= minRaw) return outMin
        val clamped = raw.coerceAtMost(maxRaw)
        val lo = ln(minRaw.toDouble() + 1.0)
        val hi = ln(maxRaw.toDouble() + 1.0)
        val cur = ln(clamped.toDouble() + 1.0)
        val ratio = ((cur - lo) / (hi - lo)).coerceIn(0.0, 1.0)
        return (outMin + ratio * (outMax - outMin)).roundToInt().coerceIn(outMin, outMax)
    }
}
