package com.example

import com.example.engine.lens.Norm
import org.junit.Assert.assertEquals
import org.junit.Test

class NormTest {
    @Test
    fun `arabic normalization folds hamza ta marbuta ya and strips diacritics`() {
        assertEquals("ان", Norm.of("ar", "إن"))
        assertEquals("ان", Norm.of("ar", "أن"))
        assertEquals("المدرسه", Norm.of("ar", "المدرسة"))
        assertEquals("علي", Norm.of("ar", "على"))
        assertEquals("سؤال".let { Norm.of("ar", it) }, "سوال")
        assertEquals("كتب", Norm.of("ar", "كَتَبَ"))
        assertEquals("تمام", Norm.of("ar", "تـــمام"))
        assertEquals("شاي", Norm.of("ar", "شائ"))
    }

    @Test
    fun `english and latin normalization strips case apostrophes accents and ligatures`() {
        assertEquals("the", Norm.of("en", "The"))
        assertEquals("dont", Norm.of("en", "don't"))
        assertEquals("cafe", Norm.of("fr", "Café"))
        assertEquals("strasse", Norm.of("de", "Straße"))
        assertEquals("coeur", Norm.of("fr", "cœur"))
        assertEquals("aeon", Norm.of("en", "æon"))
    }
}
