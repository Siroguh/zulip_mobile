package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AccountUnreadsTest {
    private val first = WorkspaceId("https://one.example.org", 1)
    private val second = first.copy(userId = 2)
    private val third = first.copy(origin = "https://two.example.org")

    @Test fun `a notification invalidates an in flight check and the recent count while paused`() = runTest {
        var calls = 0
        val counts = AccountUnreads(backgroundScope, { testScheduler.currentTime }) {
            val n = ++calls
            withContext(NonCancellable) { delay(if (n == 1) 100 else 5) }
            UnreadTotal(n)
        }
        counts.resume(setOf(first)); runCurrent()
        counts.invalidate(first); advanceTimeBy(150)
        assertEquals(UnreadTotal(2), counts.state.value[first]?.total)
        counts.pause(); counts.invalidate(first); runCurrent()
        assertEquals(2, calls)
        counts.resume(setOf(first)); advanceTimeBy(10)
        assertEquals(UnreadTotal(3), counts.state.value[first]?.total)
        counts.pause()
    }

    @Test fun `foreground checks are bounded coalesced and isolated by server and user`() = runTest {
        var active = 0
        var peak = 0
        val requests = mutableListOf<WorkspaceId>()
        val expected = mapOf(first to UnreadTotal(4), second to UnreadTotal(0), third to UnreadTotal(50, true))
        val counts = AccountUnreads(backgroundScope, { testScheduler.currentTime }) { id ->
            requests += id
            peak = maxOf(peak, ++active)
            delay(20)
            active--
            expected.getValue(id)
        }
        counts.resume(expected.keys); runCurrent()
        counts.refresh(force = true); advanceTimeBy(50)
        assertEquals(2, peak)
        assertEquals(expected, counts.state.value.mapValues { it.value.total })
        counts.refresh(); runCurrent()
        assertEquals(3, requests.size)
        advanceTimeBy(120_000)
        assertEquals(6, requests.size)
        counts.pause(); counts.refresh(force = true); advanceTimeBy(240_000)
        assertEquals(6, requests.size)
        counts.resume(setOf(second)); runCurrent()
        assertEquals(setOf(second), counts.state.value.keys)
        assertEquals(second, requests.last())
        assertEquals(7, requests.size)
        counts.pause()
    }

    @Test fun `late snapshots cannot restore removed accounts or overwrite newer results after resume`() = runTest {
        var n = 0
        val counts = AccountUnreads(backgroundScope, { testScheduler.currentTime }) {
            val value = ++n
            withContext(NonCancellable) { delay(if (value < 3) 150 else 5) }
            UnreadTotal(value)
        }
        counts.resume(setOf(first, second)); runCurrent()
        counts.resume(setOf(second)); advanceTimeBy(200)
        assertEquals(mapOf(second to AccountCount(UnreadTotal(3))), counts.state.value)
        counts.resume(emptySet()); advanceTimeBy(240_000)
        assertTrue(counts.state.value.isEmpty())
        assertEquals(3, n)
    }

    @Test fun `network loss labels the last count and denied access removes it without affecting other accounts`() = runTest {
        var error: Problem? = null
        val counts = AccountUnreads(backgroundScope, { testScheduler.currentTime }) { id ->
            if (id == first) error?.let { throw ChatFailure(it) }
            UnreadTotal(3)
        }
        counts.resume(setOf(first, second)); runCurrent()
        error = Problem.Network
        counts.refresh(force = true); runCurrent()
        assertEquals(AccountCount(UnreadTotal(3), failed = true), counts.state.value[first])
        error = Problem.Credentials
        counts.refresh(force = true); runCurrent()
        assertEquals(AccountCount(failed = true), counts.state.value[first])
        assertEquals(AccountCount(UnreadTotal(3)), counts.state.value[second])
        counts.pause()
    }
}
