package chat.rill.server

import chat.rill.core.*

/** A fresh, memory-only workspace each time the demo is opened. */
class DemoClient(load: (String) -> String, private val now: () -> Long = { System.currentTimeMillis() / 1000 }) : ChatClient {
    override val organization = "Northstar · Demo"
    override val me = json.decodeFromString<User>(load("profile.json")).person()
    private val channels = json.decodeFromString<Subscriptions>(load("subscriptions.json")).subscriptions.map(Stream::channel)
    private val people = json.decodeFromString<Members>(load("members.json")).members.map(User::person)
    private var history = json.decodeFromString<Messages>(load("messages.json")).page(me).messages.let { messages ->
        val offset = now() - messages.last().timestamp - 120
        messages.map { it.copy(timestamp = it.timestamp + offset) }
    }

    override suspend fun channels() = channels
    override suspend fun people() = people
    override suspend fun topics(channel: Channel) = history.asReversed().mapNotNull { message ->
        val thread = message.conversation as? Conversation.Thread ?: return@mapNotNull null
        if (thread.channel.id == channel.id) Topic(thread.topic, message.id) else null
    }.distinctBy { it.name.lowercase() }

    override suspend fun messages(feed: Feed, before: Long?, limit: Int): Page {
        val matches = history.filter { message ->
            (before == null || message.id < before) && when (feed) {
                Feed.Recent -> true
                Feed.Directs -> message.conversation is Conversation.Direct
                is Feed.Chat -> message.conversation.key == feed.conversation.key
            }
        }
        return Page(matches.takeLast(limit), matches.size <= limit)
    }

    override suspend fun send(to: Conversation, text: String): Long {
        val id = history.last().id + 1
        val html = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")
        history = history + Message(id, me, to, now(), html, false)
        return id
    }

    override suspend fun markRead(ids: List<Long>) {
        history = history.map { if (it.id in ids) it.copy(unread = false) else it }
    }
}
