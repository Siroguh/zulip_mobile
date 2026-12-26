package chat.zurill.core

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class OfflineRepliesTest {
    private val me = Person(1, "Alex")
    private val channel = Channel(20, "Design › Mobile", true)
    private val topic = Conversation.Thread(channel, "Inbox: Aa › Bb")
    private val empty = topic.copy(topic = "")
    private val group = Conversation.Direct.of(listOf(me, Person(7, "Pat"), Person(4, "Pat")), me)
    private val self = Conversation.Direct.of(listOf(me), me)
    private val destinations = listOf(topic, empty, group, self)
    private val copy = OfflineCopy.capture(destinations.mapIndexed { i, chat ->
        Message(i + 1L, me, chat, 1, "Body", true)
    }, emptySet(), "General", 50, mapOf(channel.id to Subscription(channel)), emptyMap())

    @Test fun `retain exact destinations and resume only the separate offline text after a restart`() = runTest {
        val original = LocalDraft(topic, "Active", SendAttempt(UUID.randomUUID(), topic.topic, uncertain = true))
        val other = LocalDraft(group, "Scheduled", parked = UUID.randomUUID(), unconfirmedSchedule = 23L)
        var saved = listOf(original, other)
        fun open() = LocalDrafts(this, DraftStorage(saved) { saved = it })
        val drafts = open()
        val replies = OfflineReplies(drafts, { copy }) { 51 }
        assertEquals(destinations.associateBy { it.key }, copy.destinations)
        for (chat in destinations) replies.edit(copy, chat.key, "  ${chat.key}\n ")
        replies.flush()
        assertEquals(6, saved.size)
        assertSame(original, drafts[topic.key])
        assertSame(other, drafts[other.key])
        assertEquals(4, saved.count { it.offline && it.parked != null })
        val restored = open()
        val after = OfflineReplies(restored, { copy }) { 52 }
        assertEquals("  ${group.key}\n ", after.text(group.key).first())
        val id = saved.single { it.offline && it.chat.key == topic.key }.parked
        after.edit(copy, topic.key, "Updated")
        after.edit(copy, group.key, "")
        after.flush()
        assertEquals(5, saved.size)
        val update = saved.single { it.parked == id }
        assertEquals("Updated", update.text)
        assertTrue(restored.activate(update))
        assertFalse(restored[topic.key]!!.offline)
        assertEquals("", after.text(topic.key).first())
        assertSame(original.retry, restored.state.value.single { it.text == "Active" }.retry)
        assertSame(other, restored[other.key])
        assertTrue(copy.rows.all { it.unread })
    }

    @Test fun `legacy expired stale or foreign copies cannot create a reply or redirect one`() = runTest {
        var current: OfflineCopy? = copy
        var now = 49L
        val drafts = LocalDrafts(this, null)
        val replies = OfflineReplies(drafts, { current }) { now }
        replies.edit(copy, topic.key, "early")
        now = 50 + OfflineCopy.lifetime
        replies.edit(copy, topic.key, "expired")
        now = 51
        replies.edit(copy.copy(), topic.key, "other account")
        replies.edit(copy, "missing", "wrong key")
        for (bad in listOf(copy.copy(destinations = emptyMap()), copy.copy(rows = emptyList()),
            copy.copy(destinations = mapOf(topic.key to empty)))) {
            current = bad
            replies.edit(bad, topic.key, "missing or mismatched")
        }
        current = null
        replies.edit(copy, group.key, "removed")
        assertTrue(drafts.state.value.isEmpty())
    }

    @Test fun `reconnect waits for the newest encrypted draft and storage errors stay retryable`() = runTest {
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var saved = emptyList<LocalDraft>()
        var failing = false
        val current = copy.copy(savedAt = System.currentTimeMillis() / 1000)
        val replies = OfflineReplies(this, DraftStorage(saved) {
            started.complete(Unit)
            finish.await()
            if (failing) error("unavailable")
            saved = it
        }, current)
        replies.edit(current, topic.key, "One")
        started.await()
        replies.edit(current, topic.key, "Two")
        val flushing = async { replies.flush() }
        finish.complete(Unit)
        flushing.await()
        assertEquals("Two", saved.single().text)
        failing = true
        replies.edit(current, topic.key, "Three")
        assertEquals(Problem.Storage, (runCatching { replies.flush() }.exceptionOrNull() as ChatFailure).problem)
        assertTrue(replies.failed.value)
        failing = false
        replies.flush()
        assertFalse(replies.failed.value)
        assertEquals("Three", saved.single().text)
    }
}
