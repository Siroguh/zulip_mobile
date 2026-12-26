package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

internal val Privacy.property get() = when (this) {
    Privacy.DirectTyping -> "send_private_typing_notifications"
    Privacy.ChannelTyping -> "send_stream_typing_notifications"
    Privacy.ReceiveTyping -> "receives_typing_notifications"
    Privacy.ReadReceipts -> "send_read_receipts"
    Privacy.Presence -> "presence_enabled"
}

internal suspend fun Api.sendTyping(target: TypingTarget, start: Boolean) {
    val op = if (start) "start" else "stop"
    if (target.editing != null) {
        post("messages/${target.editing}/typing", mapOf("op" to op))
        return
    }
    val destination = when (val chat = target.chat) {
        is Conversation.Thread -> mapOf("type" to "channel", "stream_id" to chat.channel.id.toString(), "topic" to chat.topic)
        is Conversation.Direct -> mapOf("type" to "direct", "to" to json.encodeToString(chat.people.map { it.id }))
    }
    post("typing", destination + ("op" to op))
}

internal fun JsonObject.privacy() = Privacy.entries.mapNotNull { setting ->
    (get(setting.property) as? JsonPrimitive)?.booleanOrNull?.let { setting to it }
}.toMap()

internal fun List<JsonObject>.privacyUpdates() = mapNotNull { event ->
    if (event.string("type") != "user_settings" || event.string("op") != "update") return@mapNotNull null
    val setting = Privacy.entries.find { it.property == event.string("property") } ?: return@mapNotNull null
    (event["value"] as? JsonPrimitive)?.booleanOrNull?.let { setting to it }
}.toMap()

internal fun JsonObject.string(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.number(key: String) = (get(key) as? JsonPrimitive)?.longOrNull

internal fun JsonObject.typingUpdate(me: Person): Pair<Typist, Boolean>? {
    val edit = when (string("type")) {
        "typing" -> false
        "typing_edit_message" -> true
        else -> return null
    }
    val start = when (string("op")) {
        "start" -> true
        "stop" -> false
        else -> return null
    }
    val actor = (if (edit) number("sender_id") else (get("sender") as? JsonObject)?.number("user_id")) ?: return null
    val message = if (edit) number("message_id") ?: return null else null
    val target = if (edit) get("recipient") as? JsonObject ?: return null else this
    val key = when (target.string(if (edit) "type" else "message_type")) {
        "stream", "channel" -> topicKey(target.number(if (edit) "channel_id" else "stream_id") ?: return null,
            target.string("topic") ?: return null)
        "direct" -> {
            val users = target[if (edit) "user_ids" else "recipients"] as? JsonArray ?: return null
            val people = users.map {
                val id = if (edit) (it as? JsonPrimitive)?.longOrNull else (it as? JsonObject)?.number("user_id")
                Person(id ?: return null, "")
            }
            if (people.none { it.id == me.id } || people.none { it.id == actor }) return null
            Conversation.Direct.of(people, me).key
        }
        else -> return null
    }
    return Typist(key, actor, message) to start
}
