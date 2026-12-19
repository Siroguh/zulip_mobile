package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable private data class Scheduled(@SerialName("scheduled_messages") val messages: List<WireScheduled>)
@Serializable private data class WireScheduled(
    @SerialName("scheduled_message_id") val id: Long,
    @SerialName("scheduled_delivery_timestamp") val at: Long,
    val type: String, val to: JsonElement, val topic: String = "", val content: String, val failed: Boolean = false,
) {
    fun audience() = Audience(type, when (to) {
        is JsonArray -> to.map { it.jsonPrimitive.long }
        else -> listOf(to.jsonPrimitive.long)
    }, topic)
}

@Serializable private data class Reminders(val reminders: List<WireReminder>)
@Serializable private data class WireReminder(
    @SerialName("reminder_id") val id: Long,
    @SerialName("reminder_target_message_id") val messageId: Long,
    @SerialName("scheduled_delivery_timestamp") val at: Long,
    val content: String, val failed: Boolean = false,
)

private val ScheduleKind.path get() = when (this) {
    ScheduleKind.Messages -> "scheduled_messages"
    ScheduleKind.Reminders -> "reminders"
}

internal class ScheduleApi(private val api: Api, private val me: Person) : ScheduleClient {
    override suspend fun pending(kind: ScheduleKind) = when (kind) {
        ScheduleKind.Messages -> {
            val messages = api.get<Scheduled>(kind.path).messages
            val targets = messages.map(WireScheduled::audience)
            val resolved = api.resolve(targets, me)
            messages.mapIndexed { index, message ->
                val chat = resolved[targets[index]] ?: throw ChatFailure(Problem.Server)
                Delivery(DeliveryTarget.Message(chat), message.content, message.at, message.id, message.failed)
            }
        }
        ScheduleKind.Reminders -> api.get<Reminders>(kind.path).reminders.map {
            Delivery(DeliveryTarget.Reminder(it.messageId), it.content, it.at, it.id, it.failed)
        }
    }

    override suspend fun schedule(delivery: Delivery): Long {
        val path = delivery.kind.path
        val fields = buildMap {
            put("scheduled_delivery_timestamp", delivery.at.toString())
            when (val target = delivery.target) {
                is DeliveryTarget.Message -> {
                    putAll(target.chat.destination())
                    put("content", delivery.content)
                    if (delivery.id == null) put("read_by_sender", (!target.chat.isSelfDm(me)).toString())
                }
                is DeliveryTarget.Reminder -> {
                    require(delivery.id == null)
                    put("message_id", target.messageId.toString())
                    if (delivery.content.isNotBlank()) put("note", delivery.content)
                }
            }
        }
        delivery.id?.let {
            api.form<JsonObject>("PATCH", "$path/$it", fields)
            return it
        }
        val field = if (delivery.kind == ScheduleKind.Messages) "scheduled_message_id" else "reminder_id"
        return api.post(path, fields).getValue(field).jsonPrimitive.long
    }

    override suspend fun unschedule(kind: ScheduleKind, id: Long) {
        api.form<JsonObject>("DELETE", "${kind.path}/$id", emptyMap())
    }
}

internal fun Conversation.isSelfDm(me: Person) = this is Conversation.Direct && people.singleOrNull()?.id == me.id
