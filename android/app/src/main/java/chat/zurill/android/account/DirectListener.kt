package chat.zurill.android.account

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import chat.zurill.server.ExpiredQueue
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow

internal enum class DirectIssue { Connection, Server, Expired, RateLimit, CheckNetwork, CheckServer, CheckRateLimit }

private const val INITIAL_RETRY = 2_000L
private const val MAX_RETRY = 30_000L
private const val STABLE = 60_000L
private const val CATCH_UP = 60_000L

/** One main-thread listener per request. A manual retry or credential replacement
 * gets a new identity, but inherits outstanding failures and server waits. */
internal class DirectListener(previous: DirectListener? = null, private val manualRetry: Boolean = false) {
    private class Limit(val start: Long, val duration: Long, val issue: DirectIssue) {
        fun remaining(now: Long) = duration - (now - start)
    }

    private var limit: Limit? = previous?.limit
    private var connection: DirectIssue? = previous?.connection
    private var checking: DirectIssue? = previous?.checking
    val issue: DirectIssue? get() = limit?.issue ?: connection ?: checking

    suspend fun listenForAlerts(
        events: (onRecovered: (() -> Unit)?) -> Flow<Unit>,
        check: suspend () -> Unit,
        report: (DirectIssue?) -> Unit,
        wait: suspend (Long) -> Unit = { delay(it) },
        millis: () -> Long = { System.nanoTime() / 1_000_000 },
    ) = coroutineScope {
        val signals = Channel<Unit>(Channel.CONFLATED)
        fun failed(error: ChatFailure, snapshot: Boolean, backoff: Long): DirectIssue {
            ensureActive()
            val problem = when (error.problem) {
                Problem.Network -> if (snapshot) DirectIssue.CheckNetwork else DirectIssue.Connection
                Problem.Server -> if (snapshot) DirectIssue.CheckServer else DirectIssue.Server
                Problem.RateLimit -> if (snapshot) DirectIssue.CheckRateLimit else DirectIssue.RateLimit
                else -> throw error
            }
            if (error.problem == Problem.RateLimit || error.retryInMillis != null) {
                val now = millis()
                val duration = maxOf(backoff, error.retryInMillis ?: MAX_RETRY)
                if (duration > (limit?.remaining(now) ?: 0L)) limit = Limit(now, duration, problem)
            }
            return problem
        }

        suspend fun awaitLimit() {
            while (true) {
                ensureActive()
                val current = limit ?: return
                val remaining = current.remaining(millis())
                if (remaining > 0) wait(remaining)
                // The other request may have extended the wait while this one slept.
                if (limit === current) limit = null
            }
        }

        // A failing snapshot never closes a working queue. Retry even on a quiet
        // queue, folding events received during backoff into the next snapshot.
        launch {
            while (isActive) {
                signals.receive()
                var backoff = INITIAL_RETRY
                while (isActive) {
                    awaitLimit()
                    signals.tryReceive()
                    try {
                        check()
                        break
                    } catch (error: ChatFailure) {
                        checking = failed(error, snapshot = true, backoff)
                        report(issue)
                        wait(backoff)
                        backoff = (backoff * 2).coerceAtMost(MAX_RETRY)
                    }
                }
                ensureActive()
                checking = null
                report(issue)
                wait(1_000)
            }
        }

        var catchUp: Job? = null
        var backoff = INITIAL_RETRY
        while (isActive) {
            awaitLimit()
            var stable: Job? = null
            // Registration alone doesn't prove GET /events works. Confirm recovery
            // immediately on a valid poll, but keep backoff across short connections.
            fun recovered() {
                ensureActive()
                connection = null
                report(issue)
                stable = launch {
                    wait(STABLE)
                    backoff = INITIAL_RETRY
                }
            }
            try {
                events(if (connection != null || manualRetry) ::recovered else null).collect {
                    catchUp?.cancel()
                    catchUp = null
                    signals.trySend(Unit)
                    awaitLimit()
                }
                connection = DirectIssue.Connection // Even a clean end needs a new queue.
            } catch (_: ExpiredQueue) {
                connection = DirectIssue.Expired
            } catch (error: ChatFailure) {
                connection = failed(error, snapshot = false, backoff)
            } finally {
                stable?.cancel()
            }
            ensureActive()
            report(issue)
            // Keep a single slow fallback across failed registrations. Successful
            // checks here say nothing about the health of the event connection.
            if (catchUp == null) catchUp = launch {
                while (isActive) {
                    wait(CATCH_UP)
                    signals.trySend(Unit)
                }
            }
            wait(backoff)
            backoff = (backoff * 2).coerceAtMost(MAX_RETRY)
        }
    }
}
