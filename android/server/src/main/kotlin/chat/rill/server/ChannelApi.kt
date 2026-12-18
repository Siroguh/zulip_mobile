package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class Streams(val streams: List<Stream>)
@Serializable private data class StreamDetails(val stream: Stream)
@Serializable private data class Subscribers(val subscribers: List<Long>)
@Serializable private data class CreatedChannel(val id: Long)

internal class ChannelApi(private val api: Api, private val me: Person) : ChannelClient {
    override suspend fun subscriptions() = api.get<Subscriptions>("users/me/subscriptions").subscriptions
        .filterNot { it.archived }.map(Stream::subscription)

    override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
        val before = original.options
        val changes = buildJsonArray {
            fun change(name: String, value: JsonPrimitive) = add(buildJsonObject {
                put("stream_id", original.channel.id)
                put("property", name)
                put("value", value)
            })
            if (before.pinned != options.pinned) change("pin_to_top", JsonPrimitive(options.pinned))
            if (before.muted != options.muted) change("is_muted", JsonPrimitive(options.muted))
            if (before.color != options.color) {
                require(options.validColor)
                change("color", JsonPrimitive(options.color))
            }
            for ((alert, value) in options.alerts) if (value != before.alerts[alert]) {
                val property = when (alert) {
                    ChannelAlert.Desktop -> "desktop_notifications"
                    ChannelAlert.Sound -> "audible_notifications"
                    ChannelAlert.Push -> "push_notifications"
                    ChannelAlert.Email -> "email_notifications"
                    ChannelAlert.Wildcard -> "wildcard_mentions_notify"
                }
                change(property, JsonPrimitive(value))
            }
        }
        if (changes.isNotEmpty()) api.post("users/me/subscriptions/properties", mapOf("subscription_data" to changes.toString()))
    }

    override suspend fun discover() = api.get<Streams>("streams", mapOf("include_web_public" to "true"))
        .streams.filterNot { it.archived }.map(Stream::info)

    override suspend fun channelInfo(id: Long): ChannelInfo {
        val stream = api.get<StreamDetails>("streams/$id").stream
        if (stream.id != id || stream.archived) throw ChatFailure(Problem.Server)
        return stream.info()
    }

    override suspend fun subscribers(id: Long): List<Person> {
        val ids = api.get<Subscribers>("streams/$id/members").subscribers
        if (ids.isEmpty()) return emptyList()
        val users = api.get<Members>("users").members.associateBy { it.id }
        return ids.map { users[it]?.person() ?: Person(it, "#$it") }
    }

    override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?) {
        // Zulip's name-based subscribe endpoint creates missing channels. Check for a stale selection first.
        if (channelInfo(channel.id).channel != channel) throw ChatFailure(Problem.Server)
        val fields = buildMap {
            val names = if (join) json.encodeToString(listOf(mapOf("name" to channel.name)))
                else json.encodeToString(listOf(channel.name))
            put("subscriptions", names)
            if (user != null) put("principals", json.encodeToString(listOf(user.id)))
        }
        api.form<JsonObject>(if (join) "POST" else "DELETE", "users/me/subscriptions", fields)
    }

    override suspend fun createChannel(input: NewChannel): Channel {
        val fields = buildMap {
            put("name", input.name)
            put("description", input.description)
            put("subscribers", json.encodeToString(listOf(me.id)))
            put("invite_only", input.private.toString())
            if (input.private) put("history_public_to_subscribers", input.sharedHistory.toString())
            else put("announce", input.announce.toString())
        }
        val result = api.form<CreatedChannel>("POST", "channels/create", fields)
        return Channel(result.id, input.name, input.private)
    }
}
