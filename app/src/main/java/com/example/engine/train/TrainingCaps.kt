package com.example.engine.train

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
}
