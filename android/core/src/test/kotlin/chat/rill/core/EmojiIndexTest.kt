package chat.rill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EmojiIndexTest {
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
}
