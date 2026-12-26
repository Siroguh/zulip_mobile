package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import java.util.Base64

/** Use only the authenticated payload, including for optional display text. */
sealed interface PushPayload {
    class Message(val time: Long, val target: AlertTarget, val preview: AlertPreview? = null) : PushPayload
    class Remove(val ids: Set<Long>) : PushPayload
    class Test(val time: Long) : PushPayload

    companion object {
        fun open(data: Map<String, String>, id: WorkspaceId, details: AlertDetails = AlertDetails(),
                 decrypt: (Long, ByteArray) -> ByteArray?): PushPayload? {
            val key = data["push_key_id"]?.toLongOrNull() ?: return null
            if (key !in 0..0xffffffffL || key.toString() != data["push_key_id"]) return null
            val encoded = data["encrypted_data"]?.takeIf { it.length in 56..4096 } ?: return null
            val box = try { Base64.getDecoder().decode(encoded) } catch (_: IllegalArgumentException) { return null }
            if (box.size <= 40) return null
            val plain = decrypt(key, box) ?: return null
            return try {
                val value = Json.parseToJsonElement(plain.decodeToString(throwOnInvalidSequence = true)).jsonObject
                fun number(item: JsonElement?) = (item as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
                fun ids(field: String): Set<Long>? {
                    val array = value[field] as? JsonArray ?: return null
                    return array.map { number(it) ?: return null }.toSet().takeIf { it.isNotEmpty() && it.size == array.size }
                }
                if (number(value["user_id"]) != id.userId || Account.origin(value.getValue("realm_url").jsonPrimitive.content) != id.origin ||
                    !value.getValue("realm_url").jsonPrimitive.content.startsWith("https://")) return null
                when (value["type"]) {
                    JsonPrimitive("remove") -> Remove(ids("message_ids") ?: return null)
                    JsonPrimitive("test") -> Test(number(value["time"]) ?: return null)
                    JsonPrimitive("message") -> {
                        val message = number(value["message_id"]) ?: return null
                        val target = when (value["recipient_type"]) {
                            JsonPrimitive("channel") -> {
                                val channel = number(value["channel_id"]) ?: return null
                                val topic = (value["topic"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
                                if ("recipient_user_ids" in value) return null
                                AlertTarget(message, null, channel = true, topic = AlertTarget.topic(channel, topic))
                            }
                            JsonPrimitive("direct") -> {
                                val people = ids("recipient_user_ids") ?: return null
                                if (id.userId !in people || number(value["sender_id"]) !in people || "channel_id" in value) return null
                                AlertTarget(message, people)
                            }
                            else -> return null
                        }
                        Message(number(value["time"]) ?: return null, target, value.alertPreview(target, details, push = true))
                    }
                    else -> null
                }
            } catch (_: Exception) { null } finally { plain.fill(0) }
        }
    }
}
