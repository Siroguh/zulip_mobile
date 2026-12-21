package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageWriterTest {
    private val chat = Conversation.Thread(Channel(7, "design"), "Layout")
    private val connection = WriterConnection("https://writer.example.org", "test")
    private val submissions = mutableListOf<WritingRequest>()
    private val answer = CompletableDeferred<String>()
    private val service = object : WritingService {
        override suspend fun pair(link: String) = connection
        override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
            submissions += request
            if (submissions.size == 1) error("Dropped acknowledgement")
        }
        override suspend fun answer(connection: WriterConnection, request: WritingRequest) = answer.await()
    }

    @Test fun `lost acknowledgement reuses identity and discarded work cannot restore content`() = runTest {
        var saved: WritingRequest? = null
        var paired: WriterConnection? = null
        val writer = MessageWriter(this, WriterStorage(service) { server, request -> paired = server; saved = request })
        writer.visible(true)
        writer.pair("test")
        runCurrent()
        assertSame(connection, paired)
        writer.compose(chat, "Private instruction")
        runCurrent()
        assertEquals(WritingIssue.Connection, writer.state.value.issue)
        val pending = saved!!
        assertFalse(pending.queued)
        writer.retry()
        runCurrent()
        assertEquals(listOf(pending.id, pending.id), submissions.map { it.id })
        writer.discard(pending)
        assertTrue(saved!!.queued)
        writer.discard(saved!!)
        answer.complete("Late result")
        advanceUntilIdle()
        assertNull(saved)
        assertNull(writer.state.value.request)
        writer.disconnect()
        runCurrent()
        assertNull(paired)
    }

    @Test fun `storage failure before handoff sends nothing`() = runTest {
        val writer = MessageWriter(this, WriterStorage(service, connection) { _, _ -> error("Storage") })
        writer.compose(chat, "Private instruction")
        advanceUntilIdle()
        assertEquals(WritingIssue.Storage, writer.state.value.issue)
        assertNull(writer.state.value.request)
        assertTrue(submissions.isEmpty())
    }
}
