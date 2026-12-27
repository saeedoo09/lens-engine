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

    @Test
    fun `parses telegram full export chats list messages with senders`() {
        val f = File(tmp.root, "telegram_full.json").apply {
            writeText(
                """
                {
                  "about": "Here is the data you requested.",
                  "personal_information": {"user_id": 12345, "first_name": "Omar"},
                  "chats": {
                    "about": "All chats",
                    "list": [
                      {
                        "name": "Friends",
                        "type": "personal_chat",
                        "id": 111,
                        "messages": [
                          {"id": 1, "type": "service", "text": "joined group"},
                          {"id": 2, "type": "message", "from": "Omar", "text": "ازيك يا صاحبي"},
                          {"id": 3, "type": "message", "from": "Ali", "text": ["تمام ", {"type": "bold", "text": "الحمدلله"}]}
                        ]
                      },
                      {
                        "name": "Work",
                        "type": "private_group",
                        "id": 222,
                        "messages": [
                          {"id": 10, "type": "message", "from": "Omar", "text": "Meeting at five"}
                        ]
                      }
                    ]
                  }
                }
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue("Expected TelegramJsonParser, got ${parser.id}", parser is TelegramJsonParser)
        val out = ArrayList<Pair<String?, String>>()
        parser.parseWithSender(f, Charsets.UTF_8, 0L, { false }) { s, m, _ -> out += s to m }
        assertEquals(
            listOf(
                "Omar" to "ازيك يا صاحبي",
                "Ali" to "تمام الحمدلله",
                "Omar" to "Meeting at five"
            ),
            out
        )
    }

    @Test
    fun `parses instagram messenger json fixes utf8 mojibake and does not match telegram`() {
        // UTF-8 bytes of "سلام" encoded as \u00XX Latin-1 escapes, plus "أحمد" and emoji "😊"
        val salamMojibake = "\u00d8\u00b3\u00d9\u0084\u00d8\u00a7\u00d9\u0085"
        val ahmedMojibake = "\u00d8\u00a3\u00d8\u00ad\u00d9\u0085\u00d8\u00af"
        val smileMojibake = "\u00f0\u009f\u0098\u008a"
        val f = File(tmp.root, "message_1.json").apply {
            writeText(
                """
                {
                  "participants": [{"name": "$ahmedMojibake"}, {"name": "Omar"}],
                  "messages": [
                    {
                      "sender_name": "$ahmedMojibake",
                      "timestamp_ms": 1700000000000,
                      "content": "$salamMojibake $smileMojibake",
                      "type": "Generic"
                    },
                    {
                      "sender_name": "Omar",
                      "timestamp_ms": 1700000001000,
                      "content": "Let's meet at a café",
                      "type": "Generic"
                    },
                    {
                      "sender_name": "Omar",
                      "timestamp_ms": 1700000002000,
                      "content": "Liked a message",
                      "type": "Subscribe"
                    }
                  ],
                  "title": "Chat",
                  "is_still_participant": true
                }
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertEquals("instagram_json", parser.id)
        val out = ArrayList<Pair<String?, String>>()
        parser.parseWithSender(f, Charsets.UTF_8, 0L, { false }) { s, m, _ -> out += s to m }
        assertEquals(
            listOf(
                "أحمد" to "سلام 😊",
                "Omar" to "Let's meet at a café"
            ),
            out
        )
    }

    @Test
    fun `parses chatgpt conversations json mapping parts keeping user messages`() {
        val f = File(tmp.root, "conversations.json").apply {
            writeText(
                """
                [
                  {
                    "title": "Kotlin help",
                    "mapping": {
                      "root": {"id": "root", "message": null},
                      "n1": {
                        "id": "n1",
                        "message": {
                          "author": {"role": "system"},
                          "content": {"content_type": "text", "parts": [""]}
                        }
                      },
                      "n2": {
                        "id": "n2",
                        "message": {
                          "author": {"role": "user"},
                          "content": {"content_type": "text", "parts": ["Explain coroutines simply"]}
                        }
                      },
                      "n3": {
                        "id": "n3",
                        "message": {
                          "author": {"role": "assistant"},
                          "content": {"content_type": "text", "parts": ["Coroutines are lightweight threads..."]}
                        }
                      },
                      "n4": {
                        "id": "n4",
                        "message": {
                          "author": {"role": "user"},
                          "content": {
                            "content_type": "multimodal_text",
                            "parts": [{"content_type": "image_asset_pointer"}, "شكراً يا صديقي"]
                          }
                        }
                      }
                    }
                  }
                ]
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertEquals("chatgpt_json", parser.id)
        val out = ArrayList<Pair<String?, String>>()
        parser.parseWithSender(f, Charsets.UTF_8, 0L, { false }) { s, m, _ -> out += s to m }
        assertEquals(
            listOf(
                "user" to "Explain coroutines simply",
                "user" to "شكراً يا صديقي"
            ),
            out
        )
    }

    @Test
    fun `parses claude export chat_messages text keeping human messages`() {
        val f = File(tmp.root, "claude_conversations.json").apply {
            writeText(
                """
                [
                  {
                    "uuid": "abc",
                    "name": "Android Q&A",
                    "chat_messages": [
                      {"uuid": "1", "sender": "human", "text": "ازاي احسن اداء التطبيق"},
                      {"uuid": "2", "sender": "assistant", "text": "You can profile with Android Studio."},
                      {
                        "uuid": "3",
                        "sender": "human",
                        "text": "",
                        "content": [
                          {"type": "thinking", "text": "internal"},
                          {"type": "text", "text": "Thanks for the clear answer"}
                        ]
                      }
                    ]
                  }
                ]
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertEquals("claude_json", parser.id)
        val out = ArrayList<Pair<String?, String>>()
        parser.parseWithSender(f, Charsets.UTF_8, 0L, { false }) { s, m, _ -> out += s to m }
        assertEquals(
            listOf(
                "human" to "ازاي احسن اداء التطبيق",
                "human" to "Thanks for the clear answer"
            ),
            out
        )
    }

    @Test
    fun `parses arabic whatsapp with arabic indic digits rtl and alm marks`() {
        val f = File(tmp.root, "wa_ar.txt").apply {
            writeText(
                buildString {
                    append("\u200F\u200E٢٠\u061C/١٢\u061C/٢٠٢٦، ٤:١٥\u202Fم - \u200Fأحمد: أنا عندي ٥ كتب جديدة\n")
                    append("\u200F[\u200E٢٠/١٢/٢٠٢٦، ١٦:١٦:٠٢\u200E] عمر: أهلا يا أحمد\n")
                    append("\u200F\u200E٢٠\u061C/١٢\u061C/٢٠٢٦، ٤:١٧\u202Fص - أحمد: تم حذف هذه الرسالة\n")
                    append("\u200F\u200E۲۰/۱۲/۲۰۲۶، ۵:۰۰ م - سارة: تمام أشوفك بكرة\n")
                },
                Charsets.UTF_8
            )
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertTrue("Expected WhatsAppTxtParser, got ${parser.id}", parser is WhatsAppTxtParser)
        val out = ArrayList<Pair<String?, String>>()
        parser.parseWithSender(f, Charsets.UTF_8, 0L, { false }) { s, m, _ -> out += s to m }
        assertEquals(
            listOf(
                "أحمد" to "أنا عندي ٥ كتب جديدة",
                "عمر" to "أهلا يا أحمد",
                "سارة" to "تمام أشوفك بكرة"
            ),
            out
        )
    }

    @Test
    fun `plain txt keeps word colon prefixes unless file clearly has recurring sender names`() {
        val notes = File(tmp.root, "notes_prose.txt").apply {
            writeText(
                """
                Note: remember to buy milk tomorrow
                المشكلة: البطارية تخلص بسرعة
                Step 1: open settings and check sync
                Just another regular line without colon
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val proseOut = ArrayList<Pair<String?, String>>()
        PlainTxtParser().parseWithSender(notes, Charsets.UTF_8, 0L, { false }) { s, m, _ -> proseOut += s to m }
        assertEquals("Note: remember to buy milk tomorrow", proseOut[0].second)
        assertEquals("المشكلة: البطارية تخلص بسرعة", proseOut[1].second)
        assertEquals(null, proseOut[0].first)

        val chatLog = File(tmp.root, "simple_chat.txt").apply {
            writeText(
                """
                Ali: Hello everyone
                Omar: Hi Ali how are you
                Ali: Doing great thanks
                Omar: Awesome see you soon
                """.trimIndent(),
                Charsets.UTF_8
            )
        }
        val chatOut = ArrayList<Pair<String?, String>>()
        PlainTxtParser().parseWithSender(chatLog, Charsets.UTF_8, 0L, { false }) { s, m, _ -> chatOut += s to m }
        assertEquals(
            listOf(
                "Ali" to "Hello everyone",
                "Omar" to "Hi Ali how are you",
                "Ali" to "Doing great thanks",
                "Omar" to "Awesome see you soon"
            ),
            chatOut
        )
    }

    @Test
    fun `unknown json layout is flagged unknown_json and never guessed or parsed as plain text`() {
        val f = File(tmp.root, "mystery.json").apply {
            writeText("""{"schema":"weird","entries":[{"foo":"bar","baz":123}]}""", Charsets.UTF_8)
        }
        val parser = ChatParserRegistry.selectParser(f, Charsets.UTF_8)
        assertEquals("unknown_json", parser.id)
        val out = ArrayList<String>()
        parser.parse(f, Charsets.UTF_8, 0L, { false }) { msg, _ -> out += msg }
        assertTrue(out.isEmpty())
    }
}
