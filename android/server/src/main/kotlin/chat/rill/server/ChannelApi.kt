package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class Streams(val streams: List<Stream>)
@Serializable private data class StreamDetails(val stream: Stream)
@Serializable private data class Subscribers(val subscribers: List<Long>)
@Serializable private data class CreatedChannel(val id: Long)

internal class ChannelApi(private val api: Api, private val me: Person) : ChannelClient {
    override suspend fun channels() = api.get<Subscriptions>("users/me/subscriptions").subscriptions
        .filterNot { it.archived }.map(Stream::channel)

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
