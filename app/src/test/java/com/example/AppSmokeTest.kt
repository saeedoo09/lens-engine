package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ui.TrainerStateStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class AppSmokeTest {
    @Test
    fun `lens trainer html asset contains overflow inset dialog and back fixes`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val html = ctx.assets.open("lens-trainer.html").bufferedReader(Charsets.UTF_8).use { it.readText() }
        assertTrue(html.contains("overflow-x:hidden"))
        assertTrue(html.contains("overflow-wrap:anywhere"))
        assertTrue(html.contains("function alertMsg("))
        assertTrue(html.contains("function handleBack("))
        assertTrue(html.contains("function drawWork("))
        assertTrue(html.contains("t('الأزواج','Word Pairs')"))
        assertFalse(html.contains("env(safe-area-inset"))
    }

    @Test
    fun `state store persists language theme options and edition across instances`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val s1 = TrainerStateStore(ctx)
        s1.language = "en"
        s1.theme = "dark"
        s1.selectedEdition = "public"
        s1.setOption("keepDiacritics", false)

        val s2 = TrainerStateStore(ctx)
        assertEquals("en", s2.language)
        assertEquals("dark", s2.theme)
        assertEquals("public", s2.selectedEdition)
        assertFalse(s2.getOption("keepDiacritics", true))
    }
}
