package chat.zurill.server

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

// Skip the entire nested message, including its body, during decoding.
@Serializable
private class AlertEvent(val id: Long, val type: String, val flag: String? = null)

@Serializable
private class AlertBatch(
    val events: List<AlertEvent>,
    val result: String,
    @SerialName("queue_id") val queue: String? = null,
    @SerialName("ignored_parameters_unsupported") val ignored: List<String> = emptyList(),
)

internal suspend fun Api.listenForAlerts(onRecovered: (() -> Unit)?, changed: suspend () -> Unit) {
    val registration = post("register", mapOf(
        "event_types" to """["message","update_message_flags","delete_message"]""",
        "fetch_event_types" to "[]",
        "include_subscribers" to "false",
        "client_capabilities" to clientCapabilities("bulk_message_deletion", notificationSettingsNull = false),
    ))
    val queue = (registration["queue_id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }
        ?.content ?: throw ChatFailure(Problem.Server)
    var expired = false
    try {
        registration.requireApplied()
        var cursor = (registration["last_event_id"] as? JsonPrimitive)?.takeUnless { it.isString }
            ?.longOrNull?.takeIf { it >= -1 } ?: throw ChatFailure(Problem.Server)
        // The server normally includes its timeout only with the full realm snapshot.
        val poller = eventPoller(registration.number("event_queue_longpoll_timeout_seconds")?.takeIf { it > 0 } ?: 90)
        changed() // Cover the gap before registration while new events are already queued.
        var consecutiveDrops = 0
        var probe = onRecovered != null
        while (true) {
            currentCoroutineContext().ensureActive()
            val batch = try {
                get<AlertBatch>("events", buildMap {
                    put("queue_id", queue)
                    put("last_event_id", cursor.toString())
                    if (probe) put("dont_block", "true")
                }, poller)
            } catch (failure: ChatFailure) {
                // A dropped response hasn't acknowledged its events. Repeat just this GET
                // with the same cursor before handing a longer outage to the listener.
                if (failure.problem != Problem.Network || consecutiveDrops >= 2) throw failure
                consecutiveDrops++
                delay(500L * consecutiveDrops)
                continue
            } catch (failure: ExpiredQueue) {
                expired = true
                throw failure
            }
            if (batch.result != "success" || batch.ignored.isNotEmpty() || (batch.queue != null && batch.queue != queue))
                throw ChatFailure(Problem.Server)
            consecutiveDrops = 0
            var next = cursor
            var refresh = false
            for (event in batch.events) {
                if (event.id <= cursor) continue
                next = maxOf(next, event.id)
                when (event.type) {
                    "message", "delete_message" -> refresh = true
                    "update_message_flags" -> if (event.flag == "read") refresh = true
                }
            }
            // An empty nonblocking reply confirms recovery. Proceed straight to
            // the long poll with the same cursor, without another message check.
            if (probe) {
                currentCoroutineContext().ensureActive()
                onRecovered?.invoke()
                probe = false
            } else if (next == cursor) delay(500)
            if (refresh) changed()
            cursor = next
        }
    } finally {
        if (!expired) releaseQueue(queue)
    }
}
