package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SpectatorTest {
    private val channel = Channel(10, "garden")
    private val topic = Topic("", 12)
    private val thread = Conversation.Thread(channel, topic.name)
    private fun message(id: Long) = Message(id, Person(1, "Alex"), thread, 1, "<p>Hello</p>", false)

    private inner class Visitor : SpectatorClient {
        override val origin = "https://team.example.org"
        var visible = listOf(channel)
        var gate: CompletableDeferred<Unit>? = null
        val anchors = mutableListOf<Long?>()
        var older = Page(listOf(message(9)), oldest = true, historyLimited = true)
        override suspend fun channels() = visible
        override suspend fun topics(channel: Channel) = listOf(Topic("Last year", 5), topic)
        override suspend fun messages(thread: Conversation.Thread, before: Long?): Page {
            anchors.add(before)
            gate?.let { withContext(NonCancellable) { it.await() } }
            return if (before == null) Page(listOf(message(11), message(12)), oldest = false) else older
        }
    }

    private fun TestScope.open(client: Visitor): SpectatorStore {
        val store = SpectatorStore(client, this)
        store.refresh()
        runCurrent()
        store.open(channel)
        runCurrent()
        assertEquals(topic, store.state.value.topics.first())
        store.open(topic)
        runCurrent()
        return store
    }

    @Test fun `empty topic opens as a conversation and Back reloads each parent before exiting`() = runTest {
        val visitor = Visitor()
        val store = open(visitor)
        assertEquals("", store.state.value.topic)
        store.older()
        store.older()
        runCurrent()
        store.older()
        runCurrent()
        assertEquals(listOf(null, 11L), visitor.anchors)
        val page = requireNotNull(store.state.value.page)
        assertEquals(listOf(9L, 11L, 12L), page.messages.map { it.id })
        assertTrue(page.historyLimited)
        var exited = false
        store.back { exited = true }
        runCurrent()
        assertNull(store.state.value.page)
        assertEquals(topic, store.state.value.topics.first())
        visitor.visible = emptyList()
        store.back { exited = true }
        runCurrent()
        assertFalse(exited)
        assertTrue(store.state.value.channels.isEmpty())
        store.back { exited = true }
        assertTrue(exited)
    }

    @Test fun `revoked or renamed channel drops the open page before another message request`() = runTest {
        val visitor = Visitor()
        val store = open(visitor)
        visitor.visible = listOf(channel.copy(name = "different"))
        store.older()
        runCurrent()
        assertEquals(SpectatorState(problem = Problem.Forbidden), store.state.value)
        assertEquals(listOf<Long?>(null), visitor.anchors)
        store.refresh()
        runCurrent()
        store.open(channel)
        assertNull(store.state.value.channel)
        assertEquals(visitor.visible, store.state.value.channels)
    }

    @Test fun `wrong conversation and non advancing pages discard previously displayed messages`() = runTest {
        for (row in listOf(message(11), message(9).copy(conversation = thread.copy(topic = "different")))) {
            val visitor = Visitor()
            val store = open(visitor)
            visitor.older = Page(listOf(row), oldest = true)
            store.older()
            runCurrent()
            assertEquals(SpectatorState(problem = Problem.Server), store.state.value)
        }
    }

    @Test fun `late responses cannot repopulate Back or a closed spectator session`() = runTest {
        for (exit in listOf(true, false)) {
            val gate = CompletableDeferred<Unit>()
            val store = open(Visitor().also { it.gate = gate })
            assertTrue(store.state.value.loading)
            if (exit) store.clear() else store.back { error("Not yet at the channel list") }
            runCurrent()
            gate.complete(Unit)
            runCurrent()
            if (exit) assertEquals(SpectatorState(), store.state.value)
            else assertEquals(topic, store.state.value.topics.first())
            assertNull(store.state.value.page)
        }
    }
}
