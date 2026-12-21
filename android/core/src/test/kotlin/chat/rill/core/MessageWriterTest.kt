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
        override suspend fun version(connection: WriterConnection) = "2.6.6"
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
        writer.testConnection()
        runCurrent()
        assertEquals("2.6.6", writer.state.value.version)
        assertTrue(submissions.isEmpty())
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

    @Test fun `unverified session keeps the instruction for explicit retry with the same identity`() = runTest {
        val unavailable = object : WritingService by service {
            override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
                submissions += request
                if (submissions.size == 1) throw WritingSessionFailure()
            }
        }
        val writer = MessageWriter(this, WriterStorage(unavailable, connection) { _, _ -> })
        writer.visible(true)
        writer.compose(chat, "  First\nSecond  ")
        runCurrent()
        assertEquals(WritingIssue.Session, writer.state.value.issue)
        assertFalse(writer.state.value.request!!.queued)
        writer.visible(false); writer.visible(true); runCurrent()
        assertEquals(1, submissions.size)
        writer.retry(); runCurrent()
        assertSame(submissions.first(), submissions.last())
        assertEquals("  First\nSecond  ", submissions.last().instruction)
        assertTrue(writer.state.value.request!!.queued)
        answer.complete("Reply")
        advanceUntilIdle()
        assertEquals("Reply", writer.state.value.request!!.result)
    }

    @Test fun `storage failure before handoff sends nothing`() = runTest {
        val writer = MessageWriter(this, WriterStorage(service, connection) { _, _ -> error("Storage") })
        writer.compose(chat, "Private instruction")
        advanceUntilIdle()
        assertEquals(WritingIssue.Storage, writer.state.value.issue)
        assertNull(writer.state.value.request)
        assertTrue(submissions.isEmpty())
    }

    @Test fun `failed re-pair keeps the original server and checking it never dispatches a prompt`() = runTest {
        val failing = object : WritingService by service {
            override suspend fun pair(link: String): WriterConnection = throw PairingFailure(WritingIssue.PairRejected)
            override suspend fun version(connection: WriterConnection): String {
                assertSame(this@MessageWriterTest.connection, connection)
                return "2.6.6"
            }
        }
        val writer = MessageWriter(this, WriterStorage(failing, connection) { _, _ -> fail("Unexpected write") })
        writer.pair("expired")
        runCurrent()
        assertEquals(WritingIssue.PairRejected, writer.state.value.issue)
        assertEquals(connection.origin, writer.state.value.origin)
        writer.testConnection()
        runCurrent()
        assertEquals("2.6.6", writer.state.value.version)
        assertNull(writer.state.value.issue)
        assertTrue(submissions.isEmpty())
    }
}
