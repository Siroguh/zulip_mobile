package chat.rill.server

import chat.rill.core.Change
import chat.rill.core.ChatFailure
import chat.rill.core.Problem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.util.concurrent.TimeUnit

internal class ExpiredQueue : Exception()

@Serializable
private data class Registration(
    @SerialName("queue_id") val queue: String,
    @SerialName("last_event_id") val cursor: Long,
    @SerialName("event_queue_longpoll_timeout_seconds") val timeout: Long = 90,
)

@Serializable private data class Events(val events: List<Event>)
@Serializable private data class Event(val id: Long, val type: String)

private val interests = mapOf(
    "message" to Change.NewMessage,
    "update_message" to Change.History,
    "delete_message" to Change.History,
    "update_message_flags" to Change.History,
    "reaction" to Change.History,
    "subscription" to Change.Channels,
    "stream" to Change.Channels,
    "realm_user" to Change.People,
)

private suspend fun Api.register() = form<Registration>("POST", "register", mapOf(
    "event_types" to json.encodeToString(interests.keys.toList()),
    "fetch_event_types" to "[\"realm\"]",
    "client_capabilities" to """{"empty_topic_name":true,"bulk_message_deletion":true}""",
    "apply_markdown" to "true",
))

/** Each foreground collector owns a queue. Only acknowledge events after handing them off. */
internal fun Api.eventChanges() = flow {
    var backoff = 1_000L
    while (currentCoroutineContext().isActive) {
        var registration: Registration? = null
        var expired = false
        try {
            val queue = register()
            registration = queue
            val timeout = queue.timeout.coerceIn(1, 2_147_483)
            val poller = http.newBuilder().callTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(timeout, TimeUnit.SECONDS).build()
            var cursor = queue.cursor
            emit(setOf(Change.Registered))
            while (currentCoroutineContext().isActive) {
                val batch = get<Events>("events", mapOf(
                    "queue_id" to queue.queue, "last_event_id" to cursor.toString(),
                ), poller).events.filter { it.id > cursor }
                backoff = 1_000L
                val changes = batch.mapNotNull { interests[it.type] }.toSet()
                if (changes.isNotEmpty()) emit(changes)
                // Heartbeats and unknown future event types still advance the cursor.
                if (batch.isNotEmpty()) cursor = batch.maxOf { it.id } else delay(500)
            }
        } catch (_: ExpiredQueue) {
            expired = true
        } catch (failure: ChatFailure) {
            if (failure.problem == Problem.RateLimit) backoff = 60_000L
            if (failure.problem == Problem.Credentials || failure.problem == Problem.Forbidden) {
                emit(setOf(Change.Disconnected))
                return@flow
            }
        } finally {
            if (!expired && registration != null) withContext(NonCancellable) {
                withTimeoutOrNull(3_000) {
                    try {
                        form<JsonObject>("DELETE", "events", mapOf("queue_id" to registration.queue))
                    } catch (_: ChatFailure) {
                        // The server expires abandoned queues when the connection is unavailable.
                    } catch (_: ExpiredQueue) { /* already removed */ }
                }
            }
        }
        emit(setOf(Change.Disconnected))
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(60_000L)
    }
}
