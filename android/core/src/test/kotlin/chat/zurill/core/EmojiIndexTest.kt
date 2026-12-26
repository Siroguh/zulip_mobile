package chat.zurill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EmojiIndexTest {
    @Test fun `display matches whole graphemes and rendered codes while preserving links code and source`() = runBlocking {
        val display = EmojiIndex.display()
        val body = MessageBody("""<p><span class="emoji emoji-2764">:love:</span><a href="/hi">👩‍💻🚀</a><code>🎉</code>👍🏽<img class="emoji" src="/custom" alt=":heart:"></p>""")
        val original = (body.blocks.single() as Block.Paragraph).spans
        val rows = display.expand(original)
        assertEquals(listOf("heart", "woman_technologist", "rocket"), rows.mapNotNull { it.unicode?.name })
        assertEquals("❤️", rows.first().text)
        assertEquals(listOf("👩‍💻", "🚀"), rows.filter { it.href == "/hi" }.map { it.text })
        assertEquals("🎉", rows.single { it.code }.text)
        assertEquals("/custom", rows.last().emojiSource)
        assertEquals(rows, display.expand(body.previewRuns))
        assertNull(display.choice(Emoji("heart", "2764", "realm_emoji")))
        assertEquals("❤👩‍💻🚀🎉👍🏽:heart:", body.preview)
    }

    @Test fun `composer completion respects the cursor and avoids URLs times and code`() = runBlocking {
        val index = EmojiIndex.load(EmojiCatalog())
        val before = "🚀 See :app"
        val query = Selection("${before}le:, thanks!", before.length).emojiQuery()!!
        val items = index.search(query.query)
        assertEquals("apple", items.first().emoji.name)
        val pineapple = items.single { it.emoji.name == "pineapple" }
        assertEquals("🚀 See 🍍, thanks!", query.complete(pineapple).text)
        assertEquals("👍 ", Selection(":+1", 3).emojiQuery()!!.complete(index.search("like").first()).text)
        assertEquals("Pa", Selection(":Pa", 3).emojiQuery()?.query)
        for (text in listOf(":", ":D", ":O", ":P", ":heart:", "https://host:44", "12:30", "`see :hea", "```\n:hea", "\\:hea", "a:hea", "(:)")) {
            assertNull(text, Selection(text, text.length).emojiQuery())
        }
        assertNull(Selection(":heart", 1, 6).emojiQuery())
    }

    @Test fun `picker uses Zulip names and unqualified reaction codes for native glyphs`() = runBlocking {
        val index = EmojiIndex.load(EmojiCatalog())
        assertEquals(1883, index.choices.map { it.emoji.key }.toSet().size)
        assertEquals(EmojiCategory.entries.toSet() - EmojiCategory.Custom, index.choices.map { it.category }.toSet())
        assertEquals(Emoji("+1", "1f44d"), index.search(":Thumbs Up:").first().emoji)
        assertEquals(Emoji("woman_technologist", "1f469-200d-1f4bb"), index.search("👩‍💻").single().emoji)
        val heart = index.search("love").first()
        assertEquals("❤️", heart.text)
        assertEquals(Emoji("heart", "2764"), heart.emoji)
        assertEquals(heart, index.search("❤").first())
        assertEquals("🇦🇽", index.search("islands aland", EmojiCategory.Flags).single().text)
        assertTrue(index.search("octopus", EmojiCategory.Objects).isEmpty())
    }

    @Test fun `active organization emoji and builtins with the same name remain independently selectable`() = runBlocking {
        val item = CustomEmoji("42", "octopus", "/user_avatars/1/emoji/images/42.png", null, false, 1)
        val catalog = EmojiCatalog(mapOf("42" to item, "41" to item.copy(id = "41", inactive = true)))
        val index = EmojiIndex.load(catalog)
        assertEquals(listOf(item.emoji, Emoji("octopus", "1f419")), index.search("octopus").map { it.emoji })
        assertEquals(":octopus:", index.search("", EmojiCategory.Custom).single().text)
        assertEquals("🐙", index.search("octopus", EmojiCategory.Animals).single().text)
    }

    @Test fun `topic completion preserves adjacent text and counts multi-code-point emoji against the topic limit`() = runBlocking {
        val index = EmojiIndex.topics()
        assertTrue(index.search("", EmojiCategory.Custom).isEmpty())
        val title = "🚀 :woman_tech: launch"
        val query = Selection(title, title.indexOf("tech") + 4).emojiQuery()!!
        val next = query.range.insert(index.search(query.query).first().text)
        assertEquals(Selection("🚀 👩‍💻 launch", "🚀 👩‍💻".length), next)
        assertNull(TopicRules(limit = 12).issue(next.text, TopicPolicy.RequireName))
        assertEquals(TopicIssue.TooLong, TopicRules(limit = 11).issue(next.text, TopicPolicy.RequireName))
    }
}
