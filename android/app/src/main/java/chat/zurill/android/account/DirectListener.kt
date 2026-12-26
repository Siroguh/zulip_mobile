package chat.zurill.android.account

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import chat.zurill.server.ExpiredQueue
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate

/** Registration itself signals a check, so a reconnect also covers any missed
 * events. Keep one trailing signal while checking or cooling down a busy queue. */
internal suspend fun listenForAlerts(
    events: () -> Flow<Unit>,
    check: suspend () -> Unit,
    retrying: (Boolean) -> Unit,
    wait: suspend (Long) -> Unit = { delay(it) },
    millis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    var backoff = 2_000L
    while (true) {
        currentCoroutineContext().ensureActive()
        var connected: Long? = null
        val retryAfter = try {
            events().conflate().collect {
                check()
                if (connected == null) {
                    connected = millis()
                    retrying(false)
                }
                wait(1_000)
            }
            0L // A completed stream also needs a fresh registration.
        } catch (_: ExpiredQueue) {
            0L
        } catch (e: ChatFailure) {
            currentCoroutineContext().ensureActive()
            when (e.problem) {
                Problem.Network, Problem.Server, Problem.RateLimit -> e.retryInMillis ?: 0L
                else -> throw e
            }
        }
        retrying(true)
        // A server that accepts registration and immediately drops the poll
        // must not defeat backoff. Reset only after a stable connection.
        if (connected?.let { millis() - it >= 60_000 } == true) backoff = 2_000L
        wait(maxOf(backoff, retryAfter))
        backoff = (backoff * 2).coerceAtMost(300_000L)
    }
}
