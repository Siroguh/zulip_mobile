package chat.zurill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class EmojiFrequencyTest {
    private val me = Person(1, "Alex")
    private val message = Message(1, me, Conversation.Thread(Channel(10, "design"), "Layout"), 0, "", false)
    private val heart = Emoji("heart", "2764")
    private val rocket = Emoji("rocket", "1f680")
    private val frequency = EmojiFrequency(me.id)

    private fun row(id: Long, vararg emoji: Emoji) = message.copy(id = id, reactions = emoji.map { Reaction(it, me.id) })

    @Test fun `score counts distinct messages and ties favor the newest message across overlapping pages`() = runBlocking {
        val index = EmojiIndex.topics()
        fun ranked() = frequency.choices(index).map { it.emoji }
        val alias = heart.copy(name = "love")
        val other = Reaction(Emoji("tada", "1f389"), 2)
        val page = listOf(row(1, heart), row(2, alias, heart), row(3, rocket), message.copy(id = 4, reactions = listOf(other)))
        frequency.record(page)
        frequency.record(page.takeLast(2))
        val add = MessageUpdate.React(3, Reaction(rocket, me.id), true)
        frequency.receive(listOf(add, add, MessageUpdate.React(5, other, true)))
        assertEquals(listOf(heart, rocket), ranked())
        frequency.record(listOf(row(1)))
        assertEquals(listOf(rocket, heart), ranked())
        val remove = MessageUpdate.React(2, Reaction(alias, me.id), false)
        frequency.receive(listOf(remove, remove, MessageUpdate.Delete(setOf(3))))
        assertTrue(ranked().isEmpty())
    }

    @Test fun `custom names and numeric codes cannot transfer votes across types or replacement IDs`() = runBlocking {
        val custom = CustomEmoji("2764", "heart", "/user_avatars/1/emoji/images/2764.png", null, false, 1)
        val index = EmojiIndex.load(EmojiCatalog(mapOf(custom.id to custom)))
        frequency.record(listOf(row(1, heart, custom.emoji), row(2, custom.emoji), row(3, Emoji("2764"))))
        assertEquals(listOf(custom.emoji, heart), frequency.choices(index).map { it.emoji })
        assertEquals(heart, frequency.choices(EmojiIndex.topics()).single().emoji)
        val updated = EmojiIndex.load(EmojiCatalog(mapOf(custom.id to custom.copy(inactive = true), "42" to custom.copy(id = "42"))))
        assertEquals(heart, frequency.choices(updated).single().emoji)
        frequency.receive(listOf(MessageUpdate.React(1, Reaction(heart, me.id), false)))
        assertTrue(frequency.choices(updated).isEmpty())
        assertEquals(custom.emoji, frequency.choices(index).single().emoji)
    }

    @Test fun `bounded history drops old votes and limits the picker to six available choices`() = runBlocking {
        val index = EmojiIndex.topics()
        frequency.record(listOf(row(1, heart)) + (2L..257L).map { row(it, rocket) })
        assertEquals(rocket, frequency.choices(index).single().emoji)
        frequency.clear()
        val choices = index.choices.take(17)
        frequency.record(listOf(row(5, *choices.map { it.emoji }.toTypedArray())))
        assertEquals(choices.take(6), frequency.choices(index))
        frequency.receive(choices.take(16).map { MessageUpdate.React(5, Reaction(it.emoji, me.id), false) })
        assertTrue(frequency.choices(index).isEmpty())
    }
}
