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
    private var nextId = history.last().id + 1
    private val versions = history.associate { message ->
        val source = message.html.removePrefix("<p>").removeSuffix("</p>")
            .replace("<strong>", "**").replace("</strong>", "**").replace("<code>", "`").replace("</code>", "`")
        message.id to mutableListOf(Revision(message.sender.id, message.timestamp, message.topic, source))
    }.toMutableMap()
    private val Message.topic get() = (conversation as? Conversation.Thread)?.topic.orEmpty()
    private fun render(text: String) = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\n", "<br>")

    override suspend fun channels() = channels
    override suspend fun people() = people
    override suspend fun topics(channel: Channel) = history.asReversed().mapNotNull { message ->
        val thread = message.conversation as? Conversation.Thread ?: return@mapNotNull null
        if (thread.channel.id == channel.id) Topic(thread.topic, message.id) else null
    }.distinctBy { it.name.lowercase() }

    override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
        val matches = history.filter { message ->
            when (feed) {
                Feed.Recent -> true
                Feed.Directs -> message.conversation is Conversation.Direct
                is Feed.Chat -> message.conversation.key == feed.conversation.key
                is Feed.Results -> feed.query.terms.all { matches(message, it) != it.negated }
            }
        }
        val page = when (position) {
            Position.Latest -> matches.takeLast(limit)
            is Position.Before -> matches.filter { it.id < position.id }.takeLast(limit)
            is Position.After -> matches.filter { it.id > position.id }.take(limit)
            is Position.Around -> matches.filter { it.id < position.id }.takeLast(limit / 2) +
                matches.filter { it.id >= position.id }.take(limit / 2 + 1)
        }
        return Page(page, page.firstOrNull() == matches.firstOrNull(), page.lastOrNull() == matches.lastOrNull())
    }

    private fun matches(message: Message, term: Term): Boolean {
        val value = term.operand
        val chat = message.conversation
        return when (term.operator) {
            "search" -> message.html.contains(value.trim('"'), true) || message.topic.contains(value.trim('"'), true)
            "channel" -> chat is Conversation.Thread && chat.channel.name.equals(value, true)
            "topic" -> message.topic.equals(value, true)
            "sender" -> if (value == "me") message.sender == me else message.sender.name.equals(value, true) || message.sender.id.toString() == value
            "dm" -> chat is Conversation.Direct && (chat.key == "dm:$value" || chat.title.equals(value, true))
            "is" -> when (value) {
                "starred" -> message.starred
                "unread" -> message.unread
                "mentioned" -> message.mentioned
                "dm" -> chat is Conversation.Direct
                "resolved" -> message.topic.startsWith("✔ ")
                else -> false
            }
            "has" -> value == "reaction" && message.reactions.isNotEmpty()
            else -> false
        }
    }

    override suspend fun send(to: Conversation, text: String): Long {
        val id = nextId++
        val message = Message(id, me, to, now(), render(text), false)
        history = history + message
        versions[id] = mutableListOf(Revision(me.id, message.timestamp, message.topic, text))
        return id
    }

    override suspend fun markRead(ids: List<Long>) {
        history = history.map { if (it.id in ids) it.copy(unread = false) else it }
    }

    override suspend fun source(id: Long) = versions.getValue(id).last().source
    override suspend fun revisions(id: Long) = versions.getValue(id).toList()
    override suspend fun readers(id: Long): List<Person> {
        val message = history.single { it.id == id }
        val recipients = (message.conversation as? Conversation.Direct)?.people ?: people
        return (recipients + me).distinctBy { it.id }.filterNot {
            it == message.sender || it == me && message.unread
        }
    }

    override suspend fun change(id: Long, change: MessageChange) {
        val message = history.single { it.id == id }
        val updated = when (change) {
            MessageChange.Unread -> message.copy(unread = true)
            is MessageChange.Star -> message.copy(starred = change.enabled)
            is MessageChange.React -> {
                val others = message.reactions.filterNot { it.userId == me.id && it.emoji.key == change.emoji.key }
                message.copy(reactions = if (change.add) others + Reaction(change.emoji, me.id) else others)
            }
            is MessageChange.Edit -> {
                if (message.sender != me || source(id) != change.original) throw ChatFailure(Problem.Forbidden)
                versions.getValue(id).add(Revision(me.id, now(), message.topic, change.replacement))
                message.copy(html = render(change.replacement), edited = true)
            }
            MessageChange.Delete -> {
                if (message.sender != me) throw ChatFailure(Problem.Forbidden)
                versions.remove(id)
                null
            }
        }
        history = history.mapNotNull { if (it.id == id) updated else it }
    }
}
