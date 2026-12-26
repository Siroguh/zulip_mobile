package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ComposerFilesTest {
    private val writes = mutableListOf<String>()
    private val insertions = mutableListOf<String>()
    private var allowed = true
    private var limit = 1
    private var onUpload: suspend (Upload) -> Unit = {}
    private val client = object : ComposerClient {
        override suspend fun render(text: String) = error("unused")
        override suspend fun files() = error("unused")
        override suspend fun removeFile(id: Long) = error("unused")
        override suspend fun upload(file: Upload): Attachment {
            writes.add(file.name)
            onUpload(file)
            return Attachment(file.name, "/user_uploads/1/${writes.size}")
        }
    }
    private fun TestScope.tools() = ComposerTools(client, this, { allowed }, { limit }, insertions::add)
    private fun file(name: String, size: Long? = null) = Upload(name, null, size) { error("unused") }
    private suspend fun ComposerTools.review() = panel.first { it != ComposerPanel.Working } as ComposerPanel.Files

    @Test fun `stop retains the current checkpoint and an expired transfer needs fresh confirmation to restart`() = runTest {
        val sessions = mutableListOf<Long>()
        class Transfer(override val confirmed: Long) : UploadTransfer {
            override suspend fun transfer(progress: suspend (UploadTransfer) -> Unit): Attachment {
                sessions.add(confirmed)
                if (confirmed == 4L) throw ChatFailure(Problem.UploadLost)
                progress(Transfer(4))
                delay(500)
                return Attachment("file", "/user_uploads/1/complete")
            }
        }
        val tools = ComposerTools(object : ComposerClient by client {
            override fun resumable(file: Upload) = Transfer(0)
        }, this, { allowed }, { limit }, insertions::add)
        tools.selectFiles(1, reviewSingle = true) { file("file", 8) }
        tools.upload(tools.review())
        runCurrent()
        tools.stop()
        val paused = tools.review()
        assertEquals(4L, paused.files.single().confirmed)
        tools.upload(paused)
        advanceUntilIdle()
        assertEquals(listOf(0L), sessions)
        tools.upload(paused, confirmed = true)
        advanceUntilIdle()
        val lost = tools.review()
        assertEquals(Problem.UploadLost, lost.problem)
        assertTrue(lost.files.single().uncertain)
        assertNull(lost.files.single().confirmed)
        tools.upload(paused, confirmed = true)
        tools.upload(lost)
        advanceUntilIdle()
        assertEquals(listOf(0L, 4L), sessions)
        assertTrue(insertions.isEmpty())
        tools.upload(lost, confirmed = true)
        advanceUntilIdle()
        assertEquals(listOf(0L, 4L, 0L), sessions)
        assertEquals(listOf("[file](/user_uploads/1/complete)"), insertions)
    }

    @Test fun `selection checks the entire batch before opening streams and inserts only reviewed links in order`() = runTest {
        val tools = tools()
        tools.selectFiles(21) { error("too many files") }
        runCurrent()
        assertEquals(ComposerPanel.TooManyFiles, tools.panel.value)
        val selection = listOf(file("one"), file("two", 1_048_576), file("large", 1_048_577))
        tools.selectFiles(selection.size) { selection[it] }
        val review = tools.review()
        assertTrue(writes.isEmpty())
        tools.upload(review)
        runCurrent()
        assertEquals(Problem.UploadSize, tools.review().problem)
        assertTrue(writes.isEmpty())
        tools.exclude(review.files.last())
        tools.upload(review)
        runCurrent()
        assertTrue(writes.isEmpty())
        val selected = tools.review()
        tools.upload(selected)
        tools.upload(selected)
        advanceUntilIdle()
        assertEquals(listOf("one", "two"), writes)
        assertEquals(listOf("[one](/user_uploads/1/1)\n[two](/user_uploads/1/2)"), insertions)
        assertNull(tools.panel.value)
    }

    @Test fun `stopping keeps completed links and retries only after confirming the current uncertain file`() = runTest {
        val tools = tools()
        onUpload = { if (writes.size == 2) withContext(NonCancellable) { delay(100) } }
        tools.selectFiles(3) { file("doc$it") }
        tools.upload(tools.review())
        runCurrent()
        assertEquals("doc1", tools.review().uploading?.name)
        tools.stop()
        advanceUntilIdle()
        val stopped = tools.review()
        assertEquals("doc1", stopped.files.single { it.uncertain }.file.name)
        tools.upload(stopped)
        tools.exclude(stopped.files.last())
        tools.upload(stopped, confirmed = true)
        runCurrent()
        assertEquals(2, writes.size)
        assertTrue(insertions.isEmpty())
        tools.upload(tools.review(), confirmed = true)
        advanceUntilIdle()
        assertEquals(listOf("doc0", "doc1", "doc1"), writes)
        assertEquals(listOf("[doc0](/user_uploads/1/1)\n[doc1](/user_uploads/1/3)"), insertions)
    }

    @Test fun `revoked access interrupts the queue and completed links can be recovered without reuploading`() = runTest {
        val tools = tools()
        onUpload = { allowed = false }
        tools.selectFiles(2) { file("doc$it") }
        tools.upload(tools.review())
        advanceUntilIdle()
        assertEquals(listOf("doc0"), writes)
        assertEquals(Problem.Forbidden, tools.review().problem)
        assertTrue(insertions.isEmpty())
        allowed = true
        tools.upload(tools.review())
        advanceUntilIdle()
        assertTrue(tools.review().files.all { it.result != null && !it.uncertain })
        assertTrue(insertions.isEmpty())
        allowed = true
        tools.upload(tools.review())
        advanceUntilIdle()
        assertEquals(listOf("doc0", "doc1"), writes)
        assertEquals(1, insertions.size)
    }

    @Test fun `even a single clipboard file needs an explicit current review before upload`() = runTest {
        val tools = tools()
        tools.selectFiles(1, reviewSingle = true) { file("cancelled") }
        val first = tools.review()
        tools.close()
        tools.selectFiles(1, reviewSingle = true) { file("chosen") }
        val second = tools.review()
        tools.upload(first)
        advanceUntilIdle()
        assertTrue(writes.isEmpty())
        tools.upload(second)
        advanceUntilIdle()
        assertEquals(listOf("chosen"), writes)
        assertEquals(listOf("[chosen](/user_uploads/1/1)"), insertions)
    }

    @Test fun `temporary access survives review and retry and ends on completion dismissal or workspace cancellation`() = runTest {
        val released = mutableListOf<String>()
        val workspace = Job(coroutineContext[Job])
        val tools = ComposerTools(client, this + workspace, { allowed }, { limit }, insertions::add)
        fun drop(name: String) = tools.selectFiles(1, reviewSingle = true, release = { released += name }) {
            if (name == "invalid") error("no access")
            file(name)
        }
        drop("first")
        val first = tools.review()
        drop("busy")
        onUpload = { throw ChatFailure(Problem.Network) }
        tools.upload(first)
        runCurrent()
        assertEquals(listOf("busy"), released)
        onUpload = { assertFalse(it.name in released) }
        tools.upload(tools.review(), confirmed = true)
        advanceUntilIdle()
        assertEquals(listOf("busy", "first"), released)
        drop("invalid")
        assertEquals(ComposerPanel.Failed(Problem.UploadAccess), tools.panel.first { it != ComposerPanel.Working })
        assertEquals("invalid", released.last())
        tools.close()
        drop("dismissed")
        tools.close()
        drop("last")
        tools.review()
        workspace.cancelAndJoin()
        tools.close()
        assertEquals(listOf("busy", "first", "invalid", "dismissed", "last"), released)
    }

    @Test fun `late picker callbacks cannot attach to another draft or release a newer camera capture`() = runTest {
        val tools = tools()
        val removed = mutableListOf<String>()
        fun capture(id: String) = tools.startPicker(id) { removed += id }
        assertTrue(capture("old"))
        tools.close()
        assertTrue(capture("current"))
        tools.picked("old", 1, false) { error("wrong composer") }
        tools.cancelPicker("old")
        tools.picked("current", 1, true) { file("photo.jpg") }
        val current = tools.review()
        tools.cancelPicker("current")
        assertEquals(listOf("old"), removed)
        assertTrue(writes.isEmpty())
        tools.upload(current)
        advanceUntilIdle()
        assertEquals(listOf("photo.jpg"), writes)
        assertTrue(capture("cancelled"))
        tools.cancelPicker("cancelled")
        assertTrue(capture("revoked"))
        allowed = false
        tools.picked("revoked", 1, true) { error("lost permission") }
        advanceUntilIdle()
        assertEquals(ComposerPanel.Failed(Problem.Forbidden), tools.panel.value)
        assertEquals(listOf("old", "current", "cancelled", "revoked"), removed)
    }

    @Test fun `single selection starts immediately but a lost response never silently creates another upload`() = runTest {
        val tools = tools()
        onUpload = { throw ChatFailure(Problem.Network) }
        tools.selectFiles(1) { file("[note].txt") }
        val review = tools.review()
        assertEquals(Problem.Network, review.problem)
        assertTrue(review.files.single().uncertain)
        tools.upload(review)
        runCurrent()
        assertEquals(1, writes.size)
        onUpload = {}
        tools.upload(review, confirmed = true)
        advanceUntilIdle()
        assertEquals(listOf("[note.txt](/user_uploads/1/2)"), insertions)
    }
}
