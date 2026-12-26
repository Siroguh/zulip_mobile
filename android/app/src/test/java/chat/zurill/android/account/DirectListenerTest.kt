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
    // Unconfined listeners run to their next suspension when a timer fires.
    private class Clock {
        var now = 0L
            private set
        private val timers = mutableMapOf<CompletableDeferred<Unit>, Long>()

        suspend fun waitFor(ms: Long) {
            require(ms > 0)
            val timer = CompletableDeferred<Unit>()
            timers[timer] = now + ms
            try { timer.await() } finally { timers.remove(timer) }
        }

        fun advanceTo(time: Long) {
            require(time >= now)
            while (true) {
                val next = timers.minByOrNull { it.value } ?: break
                if (next.value > time) break
                now = next.value
                check(next.key.complete(Unit))
            }
            now = time
        }
    }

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
        state.report(first, original, DirectIssue.Connection)
        state.report(other, unaffected, DirectIssue.CheckServer)
        assertEquals(mapOf(first to DirectIssue.Connection, other to DirectIssue.CheckServer), state.issues.value)
        state.reconnect(first)
        assertNotSame(original, state.listeners.value[first])
        assertSame(unaffected, state.listeners.value[other])
        state.report(first, original, null)
        assertEquals(DirectIssue.Connection, state.issues.value[first])
        state.report(first, state.listeners.value.getValue(first), null)
        assertEquals(mapOf(other to DirectIssue.CheckServer), state.issues.value)
        state.pause()
        assertEquals(setOf(first, other), state.active.value)
        assertTrue(state.listeners.value.isEmpty())
        assertTrue(state.issues.value.isEmpty())
        state.remove(first)
        state.reconnect(first)
        state.enable(other)
        state.report(other, unaffected, DirectIssue.Server)
        assertTrue(state.issues.value.isEmpty())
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
            DirectListener().listenForAlerts(events = { flow {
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
            }, report = { assertNull(it) }, wait = {})
        }
        withTimeout(2_000) { trailing.await() }
        listener.cancelAndJoin()
        assertEquals(2, checks)
        assertTrue(closed)
    }

    @Test fun `quick disconnects never look healthy and only stable delivery resets capped backoff`() = runBlocking {
        val clock = Clock()
        val attempts = mutableListOf<Long>()
        val issues = mutableListOf<DirectIssue?>()
        val job = launch(Dispatchers.Unconfined) {
            DirectListener().listenForAlerts(events = { recovered ->
                attempts += clock.now
                assertEquals(attempts.size > 1, recovered != null)
                when (attempts.size) {
                    1 -> throw ChatFailure(Problem.Network)
                    7 -> flow {
                        emit(Unit)
                        clock.waitFor(1)
                        requireNotNull(recovered).invoke()
                        clock.waitFor(60_999)
                    }
                    else -> flowOf(Unit)
                }
            }, check = {}, report = { issues += it }, wait = clock::waitFor, millis = clock::now)
        }
        clock.advanceTo(90_000)
        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L, 30_000L, 60_000L, 90_000L), attempts)
        assertTrue(issues.all { it == DirectIssue.Connection })
        clock.advanceTo(90_001)
        assertNull(issues.last())
        clock.advanceTo(153_000)
        assertEquals(153_000L, attempts.last())
        assertEquals(DirectIssue.Connection, issues.last())
        job.cancelAndJoin()
    }

    @Test fun `a successful probe clears only the connection issue and a short recovery keeps backoff`() = runBlocking {
        val clock = Clock()
        val attempts = mutableListOf<Long>()
        val issues = mutableListOf<DirectIssue?>()
        val job = launch(Dispatchers.Unconfined) {
            DirectListener().listenForAlerts(events = { recovered ->
                attempts += clock.now
                if (attempts.size == 1) throw ChatFailure(Problem.Network)
                flow {
                    emit(Unit)
                    clock.waitFor(10)
                    requireNotNull(recovered).invoke()
                    clock.waitFor(10)
                    throw ChatFailure(Problem.Server)
                }
            }, check = { throw ChatFailure(Problem.Network) }, report = { issues += it },
                wait = clock::waitFor, millis = clock::now)
        }
        clock.advanceTo(2_009)
        assertEquals(DirectIssue.Connection, issues.last())
        clock.advanceTo(2_010)
        assertEquals(DirectIssue.CheckNetwork, issues.last())
        clock.advanceTo(6_020)
        assertEquals(listOf(0L, 2_000L, 6_020L), attempts)
        assertEquals(DirectIssue.Server, issues.last())
        assertFalse(null in issues)
        job.cancelAndJoin()
    }

    @Test fun `a sustained registration outage runs bounded checks without clearing the connection issue`() = runBlocking {
        val clock = Clock()
        val checks = mutableListOf<Long>()
        val job = launch(Dispatchers.Unconfined) {
            DirectListener().listenForAlerts(events = { throw ChatFailure(Problem.Server) },
                check = { checks += clock.now }, report = { assertEquals(DirectIssue.Server, it) },
                wait = clock::waitFor, millis = clock::now)
        }
        clock.advanceTo(125_000)
        job.cancelAndJoin()
        clock.advanceTo(250_000)
        assertEquals(listOf(60_000L, 120_000L), checks)
    }

    @Test fun `check failures retry independently and new events cannot shorten a rate limit`() = runBlocking {
        val clock = Clock()
        val checks = mutableListOf<Long>()
        val issues = mutableListOf<DirectIssue?>()
        var opened = 0
        var closed = 0
        val job = launch(Dispatchers.Unconfined) {
            DirectListener().listenForAlerts(events = { flow {
                opened++
                try {
                    emit(Unit)
                    clock.waitFor(6_001)
                    emit(Unit)
                    assertTrue(clock.now >= 96_000)
                    awaitCancellation()
                } finally { closed++ }
            } }, check = {
                checks += clock.now
                when (checks.size) {
                    1 -> throw ChatFailure(Problem.Network)
                    2 -> throw ChatFailure(Problem.Server)
                    3 -> throw ChatFailure(Problem.RateLimit, 90_000)
                    else -> Unit
                }
            }, report = { issues += it }, wait = clock::waitFor, millis = clock::now)
        }
        clock.advanceTo(95_999)
        assertEquals(listOf(0L, 2_000L, 6_000L), checks)
        assertEquals(listOf(DirectIssue.CheckNetwork, DirectIssue.CheckServer, DirectIssue.CheckRateLimit), issues.distinct())
        clock.advanceTo(100_000)
        assertEquals(listOf(0L, 2_000L, 6_000L, 96_000L), checks)
        assertNull(issues.last())
        assertEquals(1, opened)
        assertEquals(0, closed)
        job.cancelAndJoin()
        assertEquals(1, closed)
    }

    @Test fun `retry now after a check failure verifies the replacement queue before long polling`() = runBlocking {
        val state = DirectConnections()
        val slot = UUID.randomUUID()
        val clock = Clock()
        val probes = mutableListOf<Boolean>()
        var checks = 0
        fun start() = launch(Dispatchers.Unconfined) {
            val request = state.listeners.value.getValue(slot)
            request.listenForAlerts(events = { recovered -> flow {
                probes += recovered != null
                emit(Unit)
                recovered?.invoke()
                awaitCancellation()
            } }, check = {
                if (++checks == 1) throw ChatFailure(Problem.Network)
            }, report = { state.report(slot, request, it) }, wait = clock::waitFor, millis = clock::now)
        }
        state.enable(slot)
        val first = start()
        assertEquals(DirectIssue.CheckNetwork, state.issues.value[slot])
        state.reconnect(slot)
        first.cancelAndJoin()
        val second = start()
        assertEquals(listOf(false, true), probes)
        assertEquals(2, checks)
        assertNull(state.issues.value[slot])
        second.cancelAndJoin()
    }

    @Test fun `event rate limit blocks fallback checks and survives a user reconnect`() = runBlocking {
        val state = DirectConnections()
        val slot = UUID.randomUUID()
        val clock = Clock()
        val attempts = mutableListOf<Long>()
        val checks = mutableListOf<Long>()
        fun start() = launch(Dispatchers.Unconfined) {
            val request = state.listeners.value.getValue(slot)
            request.listenForAlerts(events = { recovered ->
                attempts += clock.now
                if (attempts.size == 1) throw ChatFailure(Problem.RateLimit, 90_000)
                flow {
                    emit(Unit)
                    clock.waitFor(1)
                    requireNotNull(recovered).invoke()
                    awaitCancellation()
                }
            }, check = { checks += clock.now }, report = { state.report(slot, request, it) },
                wait = clock::waitFor, millis = clock::now)
        }
        state.enable(slot)
        val first = start()
        clock.advanceTo(61_000)
        state.reconnect(slot)
        first.cancelAndJoin()
        val second = start()
        clock.advanceTo(89_999)
        assertEquals(DirectIssue.RateLimit, state.issues.value[slot])
        assertEquals(listOf(0L), attempts)
        assertTrue(checks.isEmpty())
        clock.advanceTo(90_000)
        assertEquals(listOf(0L, 90_000L), attempts)
        assertEquals(listOf(90_000L), checks)
        assertEquals(DirectIssue.RateLimit, state.issues.value[slot])
        clock.advanceTo(90_001)
        assertNull(state.issues.value[slot])
        assertEquals(listOf(90_000L), checks)
        second.cancelAndJoin()
    }

    @Test fun `permission loss during a check and rejected credentials terminate the listener`() = runBlocking {
        var checks = 0
        var closed = false
        try {
            DirectListener().listenForAlerts(events = { flow {
                try { emit(Unit); awaitCancellation() } finally { closed = true }
            } }, check = { checks++; throw ChatFailure(Problem.Forbidden) }, report = { fail() })
            fail("permission failure must terminate the listener")
        } catch (e: ChatFailure) { assertEquals(Problem.Forbidden, e.problem) }
        assertEquals(1, checks)
        assertTrue(closed)
        try {
            DirectListener().listenForAlerts(events = { throw ChatFailure(Problem.Credentials) },
                check = { fail() }, report = { fail() })
            fail("credential failure must terminate the listener")
        } catch (e: ChatFailure) { assertEquals(Problem.Credentials, e.problem) }
    }
}
