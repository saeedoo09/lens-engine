package com.example

import com.example.data.HoldoutSampleEntity
import com.example.engine.lens.LexBuilder
import com.example.engine.lens.LexReader
import com.example.engine.port.EnginePort
import com.example.engine.port.TrainedLexiconStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

class EnginePortTest {
    @Test
    fun `predictions respect OWN=12, trigram x4, normalization, and deterministic tie-break`() {
        val builder = LexBuilder("en")
        builder.word("see", 200, 0)
        builder.word("you", 200, 0)
        builder.word("soon", 100, 0)
        builder.word("later", 100, 0)
        builder.word("alpha", 100, 0)
        builder.word("beta", 100, 0)
        builder.pair("you", "later", 12)
        val lex = LexReader(ByteBuffer.wrap(builder.build()))

        val basePort = EnginePort("en", lex)
        assertEquals(listOf("later"), basePort.predictions("you", 3))

        // Overlay trigram "see you -> soon" with count 4 => (4 + 12) * 4 = 64 outranks bigram "later" (12)
        val overlay = TrainedLexiconStore(
            lang = "en",
            trainedWords = mapOf("habitword" to 3),
            seedBigrams = mapOf("tie" to mapOf("beta" to 2, "alpha" to 2)),
            seedTrigrams = mapOf("see you" to mapOf("soon" to 4))
        )
        val trainedPort = EnginePort("en", lex, overlay)
        assertEquals("soon", trainedPort.predictions("you", 3, "see").first())
        assertEquals(listOf("alpha", "beta"), trainedPort.predictions("tie", 3))
        assertTrue(trainedPort.knows("habitword"))
        assertFalse(basePort.knows("habitword"))
        assertTrue(trainedPort.candidates("hab", null, 3).contains("habitword"))
    }

    @Test
    fun `evaluate measures honest Before vs After top-1 and top-3 hits on holdout samples`() {
        val lex = LexReader(ByteBuffer.wrap(LexBuilder("ar").apply {
            word("ان", 200, 0)
            word("شاء", 200, 0)
            word("الله", 200, 0)
        }.build()))

        val samples = listOf(
            HoldoutSampleEntity(lang = "ar", prev2 = "ان", prev = "شاء", target = "الله"),
            HoldoutSampleEntity(lang = "ar", prev2 = null, prev = "صباح", target = "الخير")
        )
        val before = EnginePort("ar", lex).evaluate(samples)
        assertEquals(2, before.total)
        assertEquals(0, before.top3Hits)

        val overlay = TrainedLexiconStore(
            lang = "ar",
            seedBigrams = mapOf("صباح" to mapOf("الخير" to 5)),
            seedTrigrams = mapOf("ان شاء" to mapOf("الله" to 6))
        )
        val after = EnginePort("ar", lex, overlay).evaluate(samples)
        assertEquals(2, after.total)
        assertEquals(2, after.top1Hits)
        assertEquals(2, after.top3Hits)
        assertEquals(100.0, after.top3Rate, 0.01)
    }
}
