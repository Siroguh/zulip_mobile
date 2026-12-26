package chat.zurill.server

import chat.zurill.core.*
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
    @SerialName("rendered_content") val rendered: String? = null,
)

internal fun JsonArray.reminderMarks(): Map<Long, ReminderMark> = buildMap {
    for (element in this@reminderMarks) {
        val row = element as? JsonObject ?: continue
        val id = row.number("reminder_id")?.takeIf { it > 0 } ?: continue
        val message = row.number("reminder_target_message_id")?.takeIf { it > 0 } ?: continue
        val time = row.number("scheduled_delivery_timestamp")?.takeIf { it in 1..253402300799L } ?: continue
        put(id, ReminderMark(id, message, time, (row["failed"] as? JsonPrimitive)?.booleanOrNull == true))
    }
}

internal fun List<JsonObject>.reminderChanges(): Change.Reminders? {
    val updates = mutableMapOf<Long, ReminderMark?>()
    for (event in this) if (event.string("type") == "reminders") {
        when (event.string("op")) {
            "add" -> (event["reminders"] as? JsonArray)?.let { updates.putAll(it.reminderMarks()) }
            "remove" -> event.number("reminder_id")?.let { updates[it] = null }
        }
    }
    return if (updates.isEmpty()) null else Change.Reminders(updates)
}

private val ScheduleKind.path get() = when (this) {
    ScheduleKind.Messages -> "scheduled_messages"
    ScheduleKind.Reminders -> "reminders"
}

internal class ScheduleApi(private val api: Api, private val me: Person) : ScheduleClient {
    private val features get() = SavedFeatures(api.featureLevel, api.reminderNoteLimit, api.messageLimit)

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
        ScheduleKind.Reminders -> {
            if (!features.available(kind)) throw ChatFailure(Problem.Forbidden)
            api.get<Reminders>(kind.path).reminders.map {
                Delivery(DeliveryTarget.Reminder(it.messageId), it.content, it.at, it.id, it.failed, it.rendered)
            }
        }
    }

    override suspend fun schedule(delivery: Delivery): ScheduleReceipt {
        if (!features.canSchedule(delivery)) throw ChatFailure(Problem.Forbidden)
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
                    put("message_id", target.messageId.toString())
                    if (delivery.content.isNotBlank()) put("note", delivery.content)
                }
            }
        }
        delivery.id?.let {
            api.form<JsonObject>("PATCH", "$path/$it", fields).requireApplied()
            return ScheduleReceipt(it)
        }
        val field = if (delivery.kind == ScheduleKind.Messages) "scheduled_message_id" else "reminder_id"
        val result = api.post(path, fields)
        // A successful POST with an ignored note already created a reminder. Never offer to submit it again.
        val noteIgnored = "note" in fields && result.string("result") == "success" &&
            result["ignored_parameters_unsupported"] == JsonArray(listOf(JsonPrimitive("note")))
        if (!noteIgnored) result.requireApplied()
        val id = result.number(field)?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
        return ScheduleReceipt(id, noteIgnored)
    }

    override suspend fun changeDestination(original: Delivery, edited: Delivery) {
        val chat = (edited.target as? DeliveryTarget.Message)?.chat ?: throw ChatFailure(Problem.Forbidden)
        if (!features.canChangeDestination(original) || edited.id != original.id || !features.canSchedule(edited))
            throw ChatFailure(Problem.Forbidden)
        val fields = buildMap {
            putAll(chat.destination())
            if (chat is Conversation.Thread) {
                if (api.featureLevel < 248) put("type", "stream")
                if (api.featureLevel < 334 && chat.topic.isEmpty()) throw ChatFailure(Problem.Forbidden)
            }
            if (edited.content != original.content) put("content", edited.content)
            if (edited.at != original.at || original.failed) put("scheduled_delivery_timestamp", edited.at.toString())
        }
        api.form<JsonObject>("PATCH", "${ScheduleKind.Messages.path}/${original.id}", fields).requireApplied()
    }

    override suspend fun unschedule(kind: ScheduleKind, id: Long) {
        if (!features.available(kind)) throw ChatFailure(Problem.Forbidden)
        api.form<JsonObject>("DELETE", "${kind.path}/$id", emptyMap()).requireApplied()
    }
}

internal fun Conversation.isSelfDm(me: Person) = this is Conversation.Direct && people.singleOrNull()?.id == me.id
