package chat.zurill.android.workspace

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class ChatDeletionMenuTest {
    private val me = Person(1, "Alex")
    private val bot = Person(2, "Demo bot")
    private val direct = Conversation.Direct.of(listOf(bot), me)
    private val group = Conversation.Direct.of(listOf(me, bot, Person(3, "Sam")), me)
    private val topic = Conversation.Thread(Channel(7, "design"), "Layout")
    private val state = Workspace(visit = 12, permissionVersion = 4, mutesLoaded = true, loading = false)
    private fun message(id: Long, chat: Conversation) = Message(id, me, chat, 1, "", unread = true)

    @Test fun `a transcript invalidates a review when the anchor visit or permissions change`() {
        for (chat in listOf(direct, group, topic)) {
            val open = state.copy(screen = Screen.Thread(chat), messages = listOf(message(10, chat)), draft = "Unsent")
            val review = open.deletionReview(chat, 10)
            assertEquals(ChatDeletion(chat, 10, 12, 4), review)
            assertEquals(review, open.copy(draft = "Changed").deletionReview(chat, 10))
            assertNotEquals(review, open.copy(visit = 13).deletionReview(chat, 10))
            assertNotEquals(review, open.copy(permissionVersion = 5).deletionReview(chat, 10))
            assertNull(open.copy(messages = open.messages + message(14, chat)).deletionReview(chat, 10))
        }
    }

    @Test fun `recent and direct rows require a positive server message in that conversation`() {
        val recent = state.copy(messages = listOf(message(-1, group), message(10, direct), message(12, topic)))
        val directs = recent.copy(screen = Screen.Home(Tab.Direct))
        assertEquals(ChatDeletion(direct, 10, 12, 4), directs.deletionReview(direct, 10))
        assertEquals(ChatDeletion(topic, 12, 12, 4), recent.deletionReview(topic, 12))
        assertNull(directs.deletionReview(topic, 12))
        assertNull(recent.deletionReview(group, 10))
        assertNull(recent.deletionReview(group, -1))
        assertNull(recent.deletionReview(group, null))
        assertNull(recent.copy(mutesLoaded = false).deletionReview(direct, 10))
    }

    @Test fun `an older group DM requires its own current index entry and visible recipients`() {
        val directs = state.copy(screen = Screen.Home(Tab.Direct))
        val latest = { chat: Conversation.Direct -> if (chat.key == group.key) 30L else null }
        assertEquals(ChatDeletion(group, 30, 12, 4), directs.deletionReview(group, 30, latest))
        assertNull(directs.deletionReview(direct, 30, latest))
        assertNull(directs.deletionReview(group, 29, latest))
        assertNull(directs.copy(mutedUsers = setOf(bot.id)).deletionReview(group, 30, latest))
    }

    @Test fun `topics and inbox rows have their own anchors even without a loaded preview`() {
        val topics = state.copy(screen = Screen.Topics(topic.channel), topics = listOf(Topic(topic.topic, 71)))
        assertEquals(ChatDeletion(topic, 71, 12, 4), topics.deletionReview(topic, 71))
        assertNull(topics.deletionReview(topic.copy(topic = "Other"), 71))
        val inbox = state.copy(screen = Screen.Results(Search("is:unread"), inbox = true),
            unreads = Change.Unreads(listOf(UnreadRow(group, 5, 23, 2, 0), UnreadRow(topic, 71, 71, 1, 0))))
        assertEquals(ChatDeletion(group, 23, 12, 4), inbox.deletionReview(group, 23))
        assertEquals(ChatDeletion(topic, 71, 12, 4), inbox.deletionReview(topic, 71))
        assertNull(inbox.deletionReview(group, 71))
        val page = inbox.copy(unreads = null, messages = listOf(message(23, group)))
        assertEquals(ChatDeletion(group, 23, 12, 4), page.deletionReview(group, 23))
    }

    @Test fun `channels feeds and search results never authorize a conversation review`() {
        for (screen in listOf(Screen.Home(Tab.Channels), Screen.Timeline(), Screen.Timeline(topic.channel),
            Screen.Timeline(direct = true), Screen.Results(Search("is:unread")), Screen.Directory)) {
            val page = state.copy(screen = screen, messages = listOf(message(10, direct), message(12, topic)))
            assertNull(page.deletionReview(direct, 10))
            assertNull(page.deletionReview(topic, 12))
        }
    }
}
