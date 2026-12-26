package chat.zurill.android.account

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class DirectListenerTest {
    @Test fun `pausing keeps opt ins while stopping one account or replacing its credentials isolates old collectors`() {
        val state = DirectConnections()
        val first = UUID.randomUUID()
        val other = UUID.randomUUID()
        state.enable(first)
        state.enable(other)
        val original = state.listeners.value.getValue(first)
        val unaffected = state.listeners.value.getValue(other)
        state.enable(first)
        assertSame(original, state.listeners.value[first])
        state.retry(first, original, true)
        assertEquals(setOf(first), state.retrying.value)
        state.reconnect(first)
        assertNotSame(original, state.listeners.value[first])
        assertSame(unaffected, state.listeners.value[other])
        state.retry(first, original, true)
        assertTrue(state.retrying.value.isEmpty())
        state.retry(other, unaffected, true)
        state.pause()
        assertEquals(setOf(first, other), state.active.value)
        assertTrue(state.listeners.value.isEmpty())
        assertTrue(state.retrying.value.isEmpty())
        state.remove(first)
        state.reconnect(first)
        state.enable(other)
        state.retry(other, unaffected, true)
        assertTrue(state.retrying.value.isEmpty())
        assertEquals(setOf(other), state.listeners.value.keys)
        assertEquals(setOf(other), state.active.value)
        state.remove(other)
        assertTrue(state.listeners.value.isEmpty())
        assertTrue(state.active.value.isEmpty())
    }

    @Test fun `a signal during a periodic snapshot reads the committed cursor and does not block another account`() = runBlocking {
        val checks = AlertChecks()
        val slot = UUID.randomUUID()
        val finish = CompletableDeferred<Unit>()
        var through = 10
        val periodic = launch(start = CoroutineStart.UNDISPATCHED) {
            checks.run(slot) {
                finish.await()
                through = 11
            }
        }
        val stopped = launch(start = CoroutineStart.UNDISPATCHED) {
            checks.run(slot) { fail("stopped listener must leave the queue") }
        }
        val event = async(start = CoroutineStart.UNDISPATCHED) {
            checks.run(slot) { through.also { through = 12 } }
        }
        assertFalse(event.isCompleted)
        stopped.cancelAndJoin()
        withTimeout(2_000) { checks.run(UUID.randomUUID()) { assertEquals(10, through) } }
        finish.complete(Unit)
        periodic.join()
        assertEquals(11, event.await())
        assertEquals(12, through)
    }

    @Test fun `a burst during the registration check runs one trailing check and cancellation closes the queue`() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val burst = CompletableDeferred<Unit>()
        val trailing = CompletableDeferred<Unit>()
        var checks = 0
        var closed = false
        val listener = launch {
            listenForAlerts(events = { flow {
                try {
                    emit(Unit)
                    started.await()
                    repeat(100) { emit(Unit) }
                    burst.complete(Unit)
                    awaitCancellation()
                } finally { closed = true }
            } }, check = {
                if (++checks == 1) {
                    started.complete(Unit)
                    burst.await()
                } else trailing.complete(Unit)
            }, retrying = { assertFalse(it) }, wait = {})
        }
        withTimeout(2_000) { trailing.await() }
        listener.cancelAndJoin()
        assertEquals(2, checks)
        assertTrue(closed)
    }

    @Test fun `backoff survives immediate disconnects honors retry after and resets after stable delivery`() = runBlocking {
        var attempt = 0
        var now = 0L
        var checks = 0
        val delays = mutableListOf<Long>()
        val retrying = mutableListOf<Boolean>()
        try {
            listenForAlerts(events = {
                when (++attempt) {
                    1 -> throw ChatFailure(Problem.Network)
                    2 -> throw ChatFailure(Problem.RateLimit, 17_000)
                    3, 4 -> flowOf(Unit)
                    else -> throw ChatFailure(Problem.Credentials)
                }
            }, check = { checks++ }, retrying = { retrying += it }, wait = {
                if (it == 1_000L) {
                    if (attempt == 4) now += 60_000
                } else delays += it
            }, millis = { now })
            fail("credentials failure must terminate the listener")
        } catch (e: ChatFailure) { assertEquals(Problem.Credentials, e.problem) }
        assertEquals(listOf(2_000L, 17_000L, 8_000L, 2_000L), delays)
        assertEquals(listOf(true, true, false, true, false, true), retrying)
        assertEquals(2, checks)
    }

    @Test fun `a failed check reconnects without another event and a permission loss stops retries`() = runBlocking {
        var checks = 0
        val delays = mutableListOf<Long>()
        try {
            listenForAlerts(events = { flow { emit(Unit); awaitCancellation() } }, check = {
                if (++checks == 1) throw ChatFailure(Problem.Network)
                throw ChatFailure(Problem.Forbidden)
            }, retrying = { assertTrue(it) }, wait = { delays += it })
            fail("permission failure must terminate the listener")
        } catch (e: ChatFailure) { assertEquals(Problem.Forbidden, e.problem) }
        assertEquals(2, checks)
        assertEquals(listOf(2_000L), delays)
    }
}
