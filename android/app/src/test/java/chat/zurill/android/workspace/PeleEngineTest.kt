package chat.zurill.android.workspace

import kotlinx.coroutines.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class PeleEngineTest {
    @After fun stop() = DiagramSession.stop()

    private class Page(private val reply: suspend (String) -> String) : PeleEngine.Page {
        val requests = mutableListOf<String>()
        private var pending: Job? = null
        var closed = false
        override suspend fun exchange(request: String): String {
            check(!closed)
            requests.add(request)
            pending = currentCoroutineContext().job
            return try { reply(request) } finally { pending = null }
        }
        override fun close() {
            check(!closed)
            closed = true
            pending?.cancel()
        }
    }

    @Test fun `workspace starts with the first real request and serializes subsequent diagrams`() = runBlocking {
        DiagramSession.start(workspace = true)
        val engine = DiagramSession.fallback()
        val firstReply = CompletableDeferred<String>()
        val page = Page { when (it) {
            "first" -> firstReply.await()
            "invalid" -> "3"
            else -> "png\nsvg"
        } }
        val first = async(start = CoroutineStart.UNDISPATCHED) { engine.exchange("first") { page } }
        val next = async(start = CoroutineStart.UNDISPATCHED) { engine.exchange("invalid") { error("second page") } }
        assertEquals(listOf("first"), page.requests)
        firstReply.complete("png\nsvg")
        assertEquals("png\nsvg", first.await())
        assertEquals("3", next.await())
        assertEquals("png\nsvg", engine.exchange("second") { error("second page") })
        assertEquals(listOf("first", "invalid", "second"), page.requests)
        assertFalse(page.closed)
        DiagramSession.stop()
        assertTrue(page.closed)
    }

    @Test fun `background blocks fallback and restart gets a fresh engine`() = runBlocking {
        DiagramSession.start(workspace = true)
        DiagramSession.stop() // A native-only session need never access the fallback.
        assertThrows(CancellationException::class.java) { DiagramSession.fallback() }
        DiagramSession.start(workspace = true)
        val old = DiagramSession.fallback()
        val active = Page { awaitCancellation() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { old.exchange("visible") { active } }
        DiagramSession.stop()
        DiagramSession.start(workspace = true)
        val engine = DiagramSession.fallback()
        assertNotSame(old, engine)
        val fresh = Page { "png\nsvg" }
        assertEquals("png\nsvg", engine.exchange("visible") { fresh })
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(active.closed)
        assertFalse(fresh.closed)
    }

    @Test fun `cancelled failed and dead pages are discarded without touching their replacement`() = runBlocking {
        val engine = PeleEngine(reuse = true)
        val blocked = Page { awaitCancellation() }
        val job = launch(start = CoroutineStart.UNDISPATCHED) { engine.exchange("cancel") { blocked } }
        job.cancelAndJoin()
        assertTrue(blocked.closed)
        val failed = Page { "0" }
        assertEquals("0", engine.exchange("failure") { failed })
        assertTrue(failed.closed)
        val dead = Page { "png\nsvg" }
        engine.exchange("success") { dead }
        engine.discard(dead)
        assertTrue(dead.closed)
        val replacement = Page { "png\nsvg" }
        assertEquals("png\nsvg", engine.exchange("retry") { replacement })
        engine.discard(dead)
        assertFalse(replacement.closed)
        engine.close()
        assertTrue(replacement.closed)
    }

    @Test fun `timeout closes a workspace page and unowned readers never leave an idle page`() = runBlocking {
        val timed = PeleEngine(reuse = true, timeoutMillis = 20)
        val stuck = Page { awaitCancellation() }
        assertEquals("0", timed.exchange("timeout") { stuck })
        assertTrue(stuck.closed)
        DiagramSession.start(workspace = false)
        val engine = DiagramSession.fallback()
        repeat(2) {
            val page = Page { "png\nsvg" }
            assertEquals("png\nsvg", engine.exchange("offline") { page })
            assertTrue(page.closed)
        }
    }

    @Test fun `workspace switch invalidates queued requests before opening another page`() = runBlocking {
        DiagramSession.start(workspace = true)
        val engine = DiagramSession.fallback()
        val page = Page { awaitCancellation() }
        val drawing = launch(start = CoroutineStart.UNDISPATCHED) { engine.exchange("first") { page } }
        val queued = launch(start = CoroutineStart.UNDISPATCHED) { engine.exchange("queued") { error("stale job") } }
        DiagramSession.start(workspace = true)
        assertTrue(page.closed)
        assertNotSame(engine, DiagramSession.fallback())
        drawing.join()
        assertTrue(drawing.isCancelled)
        queued.join()
        assertTrue(queued.isCancelled)
        assertEquals(listOf("first"), page.requests)
    }
}
