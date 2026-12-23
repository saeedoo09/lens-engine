package com.example

import com.example.engine.processing.ChatGptJsonParser
import com.example.engine.processing.ChatParserRegistry
import com.example.engine.processing.ClaudeJsonParser
import com.example.engine.processing.InstagramJsonParser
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
import java.nio.charset.Charset

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ChatImportParsersFixTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `parses Telegram full export chats list messages and skips service events`() {
        val f = File(tmp.root, "result.json")
        f.writeText(
            """
            {
              "about": "This is a Telegram export",
              "personal_information": {
                "first_name": "Ali",
                "last_name": "Test",
                "phone_number": "+201234567890",
                "bio": "line1",
                "birthday": "1/1/2000",
                "gender": "male",
                "website": "",
                "email": "",
                "city": "Cairo",
                "country": "Egypt",
                "language_code": "ar",
                "registration_date": "2020-01-01"
              },
              "chats": {
                "list": [
                  {
                    "name": "Family",
                    "type": "private_group",
                    "id": 1001,
                    "messages": [
                      {"id": 1, "type": "service", "date": "2026-12-20T10:00:00", "action": "join"},
                      {"id": 2, "type": "message", "date": "2026-12-20T10:01:00", "from": "Ali", "from_id": "user1", "text": "مرحبا"},
                      {"id": 3, "type": "message", "date": "2026-12-20T10:02:00", "from": "Sara", "from_id": "user2", "text": ["Hello ", {"type": "bold", "text": "Lens"}, "!"]}
                    ]
                  },
                  {
                    "name": "Work",
                    "type": "private_supergroup",
                    "id": 1002,
                    "messages": [
                      {"id": 4, "type": "message", "date": "2026-12-20T11:00:00", "from": "Omar", "from_id": "user3", "text": "Meeting at 5"}
                    ]
                  }
                ]
              }
            }
            """.trimIndent(),
            Charsets.UTF_8
        )

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is TelegramJsonParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("مرحبا", "Hello Lens!", "Meeting at 5"), out)
    }

    @Test
    fun `parses Instagram Messenger content type Generic and repairs mis-encoded UTF-8`() {
        val f = File(tmp.root, "instagram_messages.json")
        val expectedArabic = "مرحبا بكم"
        val mojibake = String(
            expectedArabic.toByteArray(Charsets.UTF_8),
            Charset.forName("windows-1252")
        )
        val json = org.json.JSONObject().apply {
            put("participants", org.json.JSONArray().put(org.json.JSONObject().put("name", "Ali")))
            put("title", "Ali and Sara")
            put(
                "messages",
                org.json.JSONArray()
                    .put(
                        org.json.JSONObject()
                            .put("sender_name", "Ali")
                            .put("timestamp_ms", 1766220000000L)
                            .put("content", mojibake)
                            .put("type", "Generic")
                    )
                    .put(
                        org.json.JSONObject()
                            .put("sender_name", "Sara")
                            .put("timestamp_ms", 1766220060000L)
                            .put("content", "Hello from Messenger")
                            .put("type", "Generic")
                    )
                    .put(
                        org.json.JSONObject()
                            .put("sender_name", "Sara")
                            .put("timestamp_ms", 1766220120000L)
                            .put("type", "Generic")
                    )
            )
        }
        f.writeText(json.toString(), Charsets.UTF_8)

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is InstagramJsonParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf(expectedArabic, "Hello from Messenger"), out)
    }

    @Test
    fun `parses ChatGPT conversations mapping message content parts`() {
        val f = File(tmp.root, "conversations.json")
        f.writeText(
            """
            [
              {
                "title": "Lens questions",
                "create_time": 1766220000,
                "mapping": {
                  "root": {"id": "root", "message": null, "parent": null, "children": ["sys"]},
                  "sys": {
                    "id": "sys",
                    "message": {"author": {"role": "system"}, "content": {"content_type": "text", "parts": [""]}},
                    "parent": "root",
                    "children": ["u1"]
                  },
                  "u1": {
                    "id": "u1",
                    "message": {"author": {"role": "user"}, "content": {"content_type": "text", "parts": ["What is Lens?"]}},
                    "parent": "sys",
                    "children": ["a1"]
                  },
                  "a1": {
                    "id": "a1",
                    "message": {"author": {"role": "assistant"}, "content": {"content_type": "text", "parts": ["Lens is an engine."]}},
                    "parent": "u1",
                    "children": []
                  }
                }
              },
              {
                "title": "Second chat",
                "mapping": {
                  "n1": {
                    "id": "n1",
                    "message": {"author": {"role": "user"}, "content": {"content_type": "text", "parts": ["Second ", "conversation"]}}
                  }
                }
              }
            ]
            """.trimIndent(),
            Charsets.UTF_8
        )

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is ChatGptJsonParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("What is Lens?", "Lens is an engine.", "Second conversation"), out)
    }

    @Test
    fun `parses Claude export chat messages text`() {
        val f = File(tmp.root, "conversations.json")
        f.writeText(
            """
            [
              {
                "uuid": "conv-1",
                "name": "Greeting",
                "chat_messages": [
                  {"uuid": "m1", "sender": "human", "text": "Hello Claude", "created_at": "2026-12-20T10:00:00Z"},
                  {"uuid": "m2", "sender": "assistant", "text": "Hello human, how can I help?", "created_at": "2026-12-20T10:01:00Z"},
                  {"uuid": "m3", "sender": "assistant", "text": "", "created_at": "2026-12-20T10:02:00Z"}
                ]
              },
              {
                "uuid": "conv-2",
                "name": "Second",
                "chat_messages": [
                  {"uuid": "m4", "sender": "human", "text": "Second chat message", "created_at": "2026-12-21T10:00:00Z"}
                ]
              }
            ]
            """.trimIndent(),
            Charsets.UTF_8
        )

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is ClaudeJsonParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(
            listOf("Hello Claude", "Hello human, how can I help?", "Second chat message"),
            out
        )
    }

    @Test
    fun `parses WhatsApp Arabic-Indic digits and RTL marks without training dates or names`() {
        val f = File(tmp.root, "whatsapp_ar.txt")
        f.writeText(
            "\u200F٢٠/١٢/٢٠٢٦\u200F، \u202B٤:١٥ م\u202C - \u200Fعلي: السلام عليكم\n" +
                "سطر تكميلي\n" +
                "\u200F٢٠/١٢/٢٠٢٦، ٤:١٦ م - سارة: كيف حالك؟\n" +
                "\u200F٢٠/١٢/٢٠٢٦، ٤:١٧ م - علي: <Media omitted>\n",
            Charsets.UTF_8
        )

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is WhatsAppTxtParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(listOf("السلام عليكم\nسطر تكميلي", "كيف حالك؟"), out)
        assertTrue(out.none { it.contains("٢٠") || it.contains("2026") || it.contains("علي:") || it.contains("سارة:") })
    }

    @Test
    fun `plain txt preserves word and label prefixes when no sender names exist`() {
        val f = File(tmp.root, "plain_notes.txt")
        f.writeText(
            "Note: call mom tomorrow\n" +
                "word: definition of lens\n" +
                "Time: 10:30 in the morning\n" +
                "TODO: review the engine\n" +
                "Just a normal sentence\n",
            Charsets.UTF_8
        )

        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue(parser is PlainTxtParser)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertEquals(
            listOf(
                "Note: call mom tomorrow",
                "word: definition of lens",
                "Time: 10:30 in the morning",
                "TODO: review the engine",
                "Just a normal sentence"
            ),
            out
        )
    }
}
