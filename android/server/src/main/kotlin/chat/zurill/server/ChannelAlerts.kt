package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

/** Match both the unread snapshot and the current message. A move between the two
 * requests must not carry a notification permission into another conversation. */
internal class ChannelAlerts private constructor(private val topics: Map<Long, String>, val wordOnly: Set<Long>, val through: Long) {
    val ids get() = topics.keys

    fun matches(message: JsonObject, alerted: Boolean = false): Boolean {
        val id = message.id("id")
        val topic = topics[id] ?: return false
        if (id in wordOnly && !alerted) return false
        return topic == topicKey(message.id("stream_id"), message.text("subject"))
    }

    companion object {
        private fun invalid(): Nothing = throw ChatFailure(Problem.Server)
        private fun JsonElement?.value() = (this as? JsonPrimitive)?.takeUnless { it.isString } ?: invalid()
        private fun JsonElement?.id() = value().longOrNull?.takeIf { it > 0 } ?: invalid()
        private fun JsonObject.id(key: String) = get(key).id()
        private fun JsonObject.text(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
        private fun JsonObject.flag(key: String) = get(key).value().booleanOrNull ?: invalid()
        private fun JsonObject.rows(key: String) = (get(key) as? JsonArray)?.map { it as? JsonObject ?: invalid() } ?: invalid()

        fun from(snapshot: JsonObject, unread: JsonObject, scope: AlertScope): ChannelAlerts {
            val settings = if (scope.channels) snapshot["user_settings"] as? JsonObject ?: invalid() else null
            val default = settings?.flag("enable_stream_push_notifications") == true
            val followed = settings?.flag("enable_followed_topic_push_notifications") == true
            val subscriptions = mutableMapOf<Long, JsonObject>()
            for (row in snapshot.rows("subscriptions")) {
                if (subscriptions.put(row.id("stream_id"), row) != null) invalid()
            }
            val policies = mutableMapOf<String, Int>()
            for (row in snapshot.rows("user_topics")) {
                val key = topicKey(row.id("stream_id"), row.text("topic_name"))
                val policy = row["visibility_policy"].value().intOrNull ?: invalid()
                if (policies.put(key, policy) != null) invalid()
            }
            val topics = mutableMapOf<Long, String>()
            val wordOnly = mutableSetOf<Long>()
            var through = 0L
            for (row in unread.rows("streams")) {
                // Even when max_message_id is absent, unmuting or following a topic
                // later must not replay old messages we already saw in this snapshot.
                val ids = row["unread_message_ids"] as? JsonArray ?: invalid()
                for (id in ids) through = maxOf(through, id.id())
                val channel = row.id("stream_id")
                val subscription = subscriptions[channel] ?: continue
                if ("is_archived" in subscription && subscription.flag("is_archived")) continue
                val key = topicKey(channel, row.text("topic"))
                val policy = policies[key] ?: 0
                when (policy) {
                    0 -> if (subscription.flag("is_muted")) continue
                    2, 3 -> Unit // Explicitly unmuted and followed topics override channel mute.
                    else -> continue
                }
                val push = scope.channels && (if (subscription["push_notifications"] == JsonNull) default else subscription.flag("push_notifications"))
                val notify = push || policy == 3 && followed
                if (!notify && !scope.words) continue
                for (id in ids) {
                    val message = id.id()
                    if (topics.put(message, key) != null) invalid()
                    if (!notify) wordOnly.add(message)
                }
            }
            return ChannelAlerts(topics, wordOnly, through)
        }
    }
}
