package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class MessageWriterTest {
    private val chat = Conversation.Thread(Channel(7, "design"), "Layout")
    private val workspace = checkNotNull(WriterWorkspace.from("sample"))
    private val connection = WriterConnection("https://writer.example.org", "test", workspace)
    private val submissions = mutableListOf<WritingRequest>()
    private val answer = CompletableDeferred<String>()
    private val service = object : WritingService {
        override suspend fun pair(link: String, workspace: WriterWorkspace) = connection
        override suspend fun version(connection: WriterConnection) = "2.6.6"
        override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
            submissions += request
            if (submissions.size == 1) error("Dropped acknowledgement")
        }
        override suspend fun answer(connection: WriterConnection, request: WritingRequest) = answer.await()
    }

    @Test fun `workspace accepts only a single literal Linux username`() {
        for (invalid in listOf("", " ", " user", "user ", "user\n", "user name", ".", "..", "a.b", "a/../b", "a/b", "a\\b",
            "~", "*", "a?", "[a]", "a{b,c}", "a%2fb", "user:host", "user@host", "-name", "123", "é", "a\u0000", "a".repeat(33))) {
            assertNull(WriterWorkspace.from(invalid))
        }
        for (name in listOf("a", "_test", "Sample-1_2", "a".repeat(32))) {
            assertEquals("/home/$name/zulip-opencode", WriterWorkspace.from(name)!!.directory)
        }
    }

    @Test fun `legacy requests wait for a committed workspace and resume only the original request`() = runTest {
        val legacy = WriterConnection(connection.origin, connection.token, null)
        for (queued in listOf(false, true)) {
            val pending = WritingRequest(chat.key, "title", "instruction", queued = queued,
                inputs = listOf(WritingFile("file.txt", "text/plain", byteArrayOf(1))))
            var saved: WriterConnection? = null
            var polls = 0
            val checking = object : WritingService by service {
                override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
                    assertSame(saved, connection)
                    assertSame(pending, request)
                    submissions += request
                }
                override suspend fun answer(connection: WriterConnection, request: WritingRequest): String {
                    assertSame(saved, connection)
                    assertEquals(pending.id, request.id)
                    polls++
                    return "done"
                }
                override suspend fun answerWithFiles(connection: WriterConnection, request: WritingRequest) =
                    WritingAnswer(answer(connection, request))
            }
            val writer = MessageWriter(this, WriterStorage(checking, legacy, pending) { next, request ->
                if (saved == null) assertSame(pending, request)
                saved = next
            })
            writer.visible(true); writer.retry(); runCurrent()
            assertTrue(writer.state.value.needsWorkspace)
            assertNull(saved)
            assertTrue(submissions.isEmpty())
            assertEquals(0, polls)
            writer.setWorkspace(workspace); runCurrent()
            assertFalse(writer.state.value.needsWorkspace)
            assertEquals(legacy.token, saved!!.token)
            assertEquals(legacy.origin, saved!!.origin)
            assertSame(workspace, saved!!.workspace)
            assertEquals(if (queued) 0 else 1, submissions.size)
            assertEquals(1, polls)
            assertEquals("done", writer.state.value.request!!.result)
            assertSame(pending.inputs.single(), writer.state.value.request!!.inputs.single())
            writer.setWorkspace(checkNotNull(WriterWorkspace.from("other"))); runCurrent()
            assertSame(workspace, saved!!.workspace)
            submissions.clear()
        }
    }

    @Test fun `missing workspace blocks tests and generation even if setup cannot be saved`() = runTest {
        val legacy = WriterConnection(connection.origin, connection.token, null)
        val writer = MessageWriter(this, WriterStorage(service, legacy) { _, _ -> error("Storage") })
        writer.testConnection(); writer.compose(chat, "instruction"); runCurrent()
        assertNull(writer.state.value.version)
        assertNull(writer.state.value.issue)
        writer.setWorkspace(workspace); runCurrent()
        assertTrue(writer.state.value.needsWorkspace)
        assertEquals(WritingIssue.Storage, writer.state.value.issue)
        writer.compose(chat, "instruction"); runCurrent()
        assertTrue(submissions.isEmpty())
        assertNull(writer.state.value.request)
    }

    @Test fun `writing files validate metadata and snapshot bytes and both bounded lists independently`() {
        val raw = "private".toByteArray()
        for (name in listOf("", " ", ".", "..", "../local", "folder\\local", "C:local", "line\r\nbreak", "a\u0000b", "a\u202eb", "é".repeat(128))) {
            assertThrows(IllegalArgumentException::class.java) { WritingFile(name, "text/plain", raw) }
        }
        for (mime in listOf("", "text", "image/*", "text/plain\nextra", "text/plain; charset=utf-8", "a/b/c")) {
            assertThrows(IllegalArgumentException::class.java) { WritingFile("a", mime, raw) }
        }
        val file = WritingFile("résumé.svg", "image/svg+xml", raw)
        val files = mutableListOf(file)
        val answer = WritingAnswer("private", files)
        val request = WritingRequest(chat.key, "label", "private", inputs = files, outputs = files)
        files.clear()
        raw.fill(0)
        file.bytes().fill(0)
        val upload = file.upload()
        assertEquals(7L, upload.size)
        repeat(2) { assertEquals("private", upload.open().use { String(it.readBytes()) }) }
        assertSame(file, request.inputs.single())
        assertSame(file, request.outputs.single())
        assertSame(file, answer.files.single())
        for (value in listOf(file, request, answer, upload)) {
            assertFalse(value.toString().contains("private"))
            assertFalse(value.toString().contains(file.name))
        }
        val large = WritingFile("large", "application/octet-stream", ByteArray(WRITING_BYTE_LIMIT / 2))
        val full = listOf(large, large)
        WritingRequest(chat.key, "", "", inputs = full, outputs = full)
        assertThrows(IllegalArgumentException::class.java) { WritingAnswer("", full + file) }
        assertThrows(IllegalArgumentException::class.java) { WritingRequest(chat.key, "", "", inputs = full + file) }
        assertThrows(IllegalArgumentException::class.java) { WritingAnswer("", List(WRITING_FILE_LIMIT + 1) { file }) }
    }

    @Test fun `files survive lost acknowledgement generation retry and restart with a file only answer`() = runTest {
        val input = WritingFile("input.txt", "text/plain", byteArrayOf(1))
        val output = WritingFile("output.txt", "text/plain", byteArrayOf(2))
        var saved: WritingRequest? = null
        var polls = 0
        val files = object : WritingService by service {
            override suspend fun answerWithFiles(connection: WriterConnection, request: WritingRequest): WritingAnswer? {
                assertSame(input, request.inputs.single())
                assertTrue(saved!!.queued)
                return when (++polls) {
                    1 -> throw GenerationFailed()
                    2 -> null
                    else -> WritingAnswer("", listOf(output), omitted = true)
                }
            }
        }
        fun restored(scope: CoroutineScope) = MessageWriter(scope, WriterStorage(files, connection, saved) { _, value -> saved = value })
        val session = CoroutineScope(coroutineContext + Job())
        val writer = restored(session)
        writer.visible(true)
        writer.compose(chat, "  ")
        writer.compose(chat, "invalid", List(WRITING_FILE_LIMIT + 1) { input })
        assertFalse(writer.state.value.saving)
        val picked = mutableListOf(input)
        writer.compose(chat, "  \n", picked)
        picked.clear()
        runCurrent()
        assertEquals(WritingIssue.Connection, writer.state.value.issue)
        writer.retry(); runCurrent()
        assertEquals(WritingIssue.Generation, writer.state.value.issue)
        assertSame(submissions[0], submissions[1])
        writer.retry(); runCurrent()
        assertNotEquals(submissions[0].id, submissions[2].id)
        assertTrue(submissions.all { it.instruction == "  \n" && it.inputs.single() === input })
        session.cancel()
        val resumed = restored(this)
        resumed.visible(true); runCurrent()
        val complete = saved!!
        assertSame(complete, resumed.state.value.request)
        assertEquals("", complete.result)
        assertTrue(complete.omitted)
        assertSame(output, complete.outputs.single())
        assertSame(input, complete.inputs.single())
        restored(this).visible(true); runCurrent()
        assertEquals(3, submissions.size)
        assertEquals(3, polls)
    }

    @Test fun `lost acknowledgement reuses identity and discarded work cannot restore content`() = runTest {
        var saved: WritingRequest? = null
        var paired: WriterConnection? = null
        val writer = MessageWriter(this, WriterStorage(service) { server, request -> paired = server; saved = request })
        writer.visible(true)
        writer.pair("test", workspace)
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
            override suspend fun pair(link: String, workspace: WriterWorkspace): WriterConnection = throw PairingFailure(WritingIssue.PairRejected)
            override suspend fun version(connection: WriterConnection): String {
                assertSame(this@MessageWriterTest.connection, connection)
                return "2.6.6"
            }
        }
        val writer = MessageWriter(this, WriterStorage(failing, connection) { _, _ -> fail("Unexpected write") })
        writer.pair("expired", workspace)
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
