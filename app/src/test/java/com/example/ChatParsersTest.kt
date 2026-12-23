package com.example

import com.example.engine.processing.ChatParserRegistry
import com.example.engine.processing.GenericJsonParser
import com.example.engine.processing.PlainTxtParser
import com.example.engine.processing.TelegramJsonParser
import com.example.engine.processing.WhatsAppTxtParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatParsersTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `parses whatsapp android ios multiline narrow nbsp and strips system noise`() {
        val f = File(tmp.root, "whatsapp.txt")
        f.writeText(
            """
            12/20/26, 4:15${'\u202F'}PM - Alice: Hello there
            second line continues
            12/20/26, 4:16${'\u202F'}PM - Bob: <Media omitted>
            [20/12/2026, 16:17:02] Omar: السلام عليكم
            [20/12/2026, 16:18:02] Omar: تم حذف هذه الرسالة
            """.trimIndent(),
            Charsets.UTF_8
        )
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is WhatsAppTxtParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("Hello there\nsecond line continues", "السلام عليكم"), out)
    }

    @Test
    fun `parses telegram json with string and entity array text skipping service events`() {
        val f = File(tmp.root, "result.json")
        f.writeText(
            """
            {
              "name": "Group",
              "messages": [
                {"id": 1, "type": "service", "text": "joined"},
                {"id": 2, "type": "message", "from": "A", "text": "Simple text"},
                {"id": 3, "type": "message", "from": "B", "text": ["Hello ", {"type": "bold", "text": "Lens"}, "!"]}
              ]
            }
            """.trimIndent(),
            Charsets.UTF_8
        )
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is TelegramJsonParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("Simple text", "Hello Lens!"), out)
    }

    @Test
    fun `parses generic json array wrapped object and jsonl`() {
        val arrFile = File(tmp.root, "arr.json").apply {
            writeText("""[{"text":"first"},{"body":"second"},"third"]""")
        }
        val arrOut = ArrayList<String>()
        val p1 = ChatParserRegistry.selectParser(arrFile, Charsets.UTF_8)
        assertTrue(p1 is GenericJsonParser)
        p1.parse(arrFile, Charsets.UTF_8, 0L, { false }) { msg, _ -> arrOut += msg }
        assertEquals(listOf("first", "second", "third"), arrOut)

        val jsonlFile = File(tmp.root, "lines.json").apply {
            writeText("{\"content\":\"alpha\"}\n{\"message\":\"beta\"}\n")
        }
        val jsonlOut = ArrayList<String>()
        GenericJsonParser().parse(jsonlFile, Charsets.UTF_8, 0L, { false }) { msg, _ -> jsonlOut += msg }
        assertEquals(listOf("alpha", "beta"), jsonlOut)
    }

    @Test
    fun `parses plain txt stripping sender prefix only when file clearly has sender names`() {
        val f = File(tmp.root, "notes.txt").apply {
            writeText("Ali: صباح الخير\nSara: Just a normal sentence\nAli: كيف الحال؟\n")
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is PlainTxtParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("صباح الخير", "Just a normal sentence", "كيف الحال؟"), out)
    }
}
