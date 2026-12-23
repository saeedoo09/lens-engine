package com.example

import com.example.engine.lens.ProjectInspector
import com.example.engine.lens.StreamingLexBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ProjectInspectorTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `finds exact files across nested github zip builds lexicons and supports edition switching`() {
        val zipBytes = buildValidEngineZip()
        val inspector = newInspector()
        val report = inspector.importProjectZip(ByteArrayInputStream(zipBytes), "GlassKeyboard-main.zip")

        val byName = report.files.associateBy { it.name }
        assertTrue(byName["Dictionary.kt"]?.found == true)
        assertTrue(byName["LexFormat.kt"]?.found == true)
        assertTrue(byName["Norm.kt"]?.found == true)
        assertTrue(byName["LexFiles.kt"]?.found == true)
        assertTrue(byName["Layouts.kt"]?.found == true)
        assertTrue(byName["Offensive.kt"]?.found == true)
        assertTrue(byName["Background.kt"]?.found == true)
        assertTrue(byName["LexGen.kt"]?.found == true)
        assertTrue(byName["seed_en.tsv"]?.found == true)
        assertEquals("found", byName["seed_en.tsv"]?.statusCode)
        assertFalse(byName["seed_ar.tsv"]?.found == true)
        assertEquals("missing", byName["seed_ar.tsv"]?.statusCode)
        assertEquals("built", byName["lex_en.pack"]?.statusCode)

        assertEquals(listOf("public", "v2"), report.availableEditions)
        assertEquals("v2", report.selectedEdition)
        assertNotNull(report.dictionaryFile)
        assertTrue(report.errors.isEmpty())
        assertEquals(1, report.builtLexicons.size)
        assertEquals(3, report.builtLexicons.first().wordCount) // hello, world, v2word

        // Add missing seed_ar.tsv manually and switch edition to public
        inspector.addMissingFile("seed_ar.tsv", ByteArrayInputStream("^\tالسلام\t10\n".toByteArray()))
        val afterAdd = inspector.inspect("GlassKeyboard-main.zip", preferredEdition = "public")
        assertTrue(afterAdd.files.first { it.name == "seed_ar.tsv" }.found)
        assertEquals("public", afterAdd.selectedEdition)
    }

    @Test
    fun `rejects avif image renamed as zip and preserves previous valid engine state`() {
        val inspector = newInspector()
        val first = inspector.importProjectZip(ByteArrayInputStream(buildValidEngineZip()), "GlassKeyboard-main.zip")
        assertEquals(3, first.builtLexicons.single().wordCount)

        // AVIF ftyp header (even if disguised with .zip name)
        val fakeAvif = byteArrayOf(
            0x00, 0x00, 0x00, 0x1C, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(),
            'a'.code.toByte(), 'v'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte()
        )
        try {
            inspector.importProjectZip(ByteArrayInputStream(fakeAvif), "photo.avif")
            fail("Expected InvalidEngineException for AVIF header")
        } catch (e: ProjectInspector.InvalidEngineException) {
            assertEquals("not_zip", e.errorCode)
        }

        // Previous engine files remain completely intact
        val preserved = inspector.inspect("GlassKeyboard-main.zip")
        assertTrue(preserved.files.first { it.name == "Dictionary.kt" }.found)
        assertEquals(3, preserved.builtLexicons.single().wordCount)
    }

    @Test
    fun `rejects unrelated zip without engine files and preserves previous engine state`() {
        val inspector = newInspector()
        inspector.importProjectZip(ByteArrayInputStream(buildValidEngineZip()), "GlassKeyboard-main.zip")

        val unrelatedZip = buildZip(
            "photos/vacation.jpg" to "not an image".toByteArray(),
            "notes/readme.md" to "hello world".toByteArray()
        )
        try {
            inspector.importProjectZip(ByteArrayInputStream(unrelatedZip), "unrelated.zip")
            fail("Expected InvalidEngineException for unrelated ZIP")
        } catch (e: ProjectInspector.InvalidEngineException) {
            assertEquals("not_engine_zip", e.errorCode)
        }

        val preserved = inspector.inspect("GlassKeyboard-main.zip")
        assertTrue(preserved.files.first { it.name == "Dictionary.kt" }.found)
        assertEquals(3, preserved.builtLexicons.single().wordCount)
    }

    @Test
    fun `cancellation during import leaves previous engine state intact`() {
        val inspector = newInspector()
        inspector.importProjectZip(ByteArrayInputStream(buildValidEngineZip()), "GlassKeyboard-main.zip")

        val calls = AtomicInteger(0)
        try {
            inspector.importProjectZip(
                input = ByteArrayInputStream(buildValidEngineZip()),
                projectName = "Cancelled.zip",
                isCancelled = { calls.incrementAndGet() >= 2 }
            )
            fail("Expected CancelledException")
        } catch (_: StreamingLexBuilder.CancelledException) {
            // expected
        }

        val preserved = inspector.inspect("GlassKeyboard-main.zip")
        assertTrue(preserved.files.first { it.name == "Dictionary.kt" }.found)
        assertEquals(3, preserved.builtLexicons.single().wordCount)
    }

    private fun newInspector(): ProjectInspector = ProjectInspector(
        projectDir = tmp.newFolder("proj_${System.nanoTime()}"),
        overridesDir = tmp.newFolder("ovr_${System.nanoTime()}"),
        lexOutDir = tmp.newFolder("lex_${System.nanoTime()}"),
        workDir = tmp.newFolder("work_${System.nanoTime()}")
    )

    private fun buildValidEngineZip(): ByteArray = buildZip(
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/Dictionary.kt" to "class Dictionary {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/lex/LexFormat.kt" to "class LexReader {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/lex/Norm.kt" to "object Norm {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/LexFiles.kt" to "object LexFiles {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/Layouts.kt" to "object Layouts {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/Offensive.kt" to "object Offensive {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/java/com/glass/keyboard/Background.kt" to "object Background {}".toByteArray(),
        "GlassKeyboard-main/lexgen/src/main/kotlin/LexGen.kt" to "fun main() {}".toByteArray(),
        "GlassKeyboard-main/app/src/main/assets/seed_en.tsv" to "^\thello\t10\n".toByteArray(),
        "GlassKeyboard-main/tools/lexicon/data/dict_en.tsv" to "hello\t200\tA\nworld\t180\tB\n".toByteArray(),
        "GlassKeyboard-main/tools/lexicon/data/ngrams_en.tsv" to "hello\tworld\t9\n".toByteArray(),
        "GlassKeyboard-main/app/src/public/lexicon/own_en.txt" to "publicword\t190\n".toByteArray(),
        "GlassKeyboard-main/app/src/v2/lexicon/own_en.txt" to "v2word\t195\n".toByteArray()
    )

    private fun buildZip(vararg entries: Pair<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return bos.toByteArray()
    }
}
