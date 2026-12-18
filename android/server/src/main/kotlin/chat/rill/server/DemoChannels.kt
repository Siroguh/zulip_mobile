package chat.rill.server

import chat.rill.core.*

internal class DemoChannels(load: (String) -> String) : ChannelClient {
    private val people = json.decodeFromString<Members>(load("members.json")).members.map(User::person)
    private val me = json.decodeFromString<User>(load("profile.json")).person()
    private val joined = json.decodeFromString<Subscriptions>(load("subscriptions.json")).subscriptions
    private val catalog = (joined + json.decodeFromString<Streams>(load("streams.json")).streams)
        .filterNot { it.archived }.associate { it.id to it.info() }.toMutableMap()
    private val members = catalog.keys.associateWith { id ->
        if (joined.any { it.id == id }) people.toMutableSet() else (people - me).toMutableSet()
    }.toMutableMap()

    private val preferences = joined.associate { it.id to it.subscription().options }.toMutableMap()
    fun options(id: Long) = preferences[id] ?: ChannelOptions()
    override suspend fun subscriptions() = catalog.values.filter { me in members.getValue(it.channel.id) }
        .map { Subscription(it.channel, options(it.channel.id)) }
    override suspend fun updateOptions(original: Subscription, options: ChannelOptions) {
        preferences[original.channel.id] = options
    }
    override suspend fun discover() = catalog.values.filter { !it.channel.private || me in members.getValue(it.channel.id) }
    override suspend fun channelInfo(id: Long) = catalog.getValue(id)
    override suspend fun subscribers(id: Long) = members.getValue(id).toList()

    override suspend fun subscribe(channel: Channel, join: Boolean, user: Person?) {
        val group = members.getValue(channel.id)
        if (join) group.add(user ?: me) else group.remove(user ?: me)
    }

    override suspend fun createChannel(input: NewChannel): Channel {
        if (catalog.values.any { it.channel.name.equals(input.name, true) }) throw ChatFailure(Problem.Server)
        val channel = Channel(catalog.keys.max() + 1, input.name, input.private)
        catalog[channel.id] = ChannelInfo(channel, input.description, sharedHistory = !input.private || input.sharedHistory)
        members[channel.id] = mutableSetOf(me)
        return channel
    }
}
