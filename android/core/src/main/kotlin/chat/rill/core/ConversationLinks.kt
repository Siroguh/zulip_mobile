package chat.rill.core

import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

fun Channel.fragment(): String {
    val slug = "$id-${name.replace(' ', '-')}"
    val encoded = slug.hashComponent()
    val hint = encoded.takeIf { it.length <= slug.length + 10 && it.length <= slug.length * 1.5 }
    return "#narrow/channel/${hint ?: id}"
}

fun Conversation.fragment(me: Person, withMessage: Long? = null): String = when (this) {
    is Conversation.Thread -> channel.fragment() + "/topic/" + topic.hashComponent() + (withMessage?.let { "/with/$it" } ?: "")
    is Conversation.Direct -> {
        // A DM permalink must identify the same conversation for every participant.
        val ids = (people.map { it.id } + me.id).toSortedSet()
        "#narrow/dm/" + ids.joinToString(",") + if (ids.size >= 3) "-group" else "-dm"
    }
}

fun Message.fragment(me: Person) = conversation.fragment(me) + "/near/$id"

sealed interface ConversationLink {
    data class ChannelLink(val id: Long, val topic: String?) : ConversationLink
    data class Direct(val ids: Set<Long>) : ConversationLink
    data class Anchored(val id: Long, val highlight: Boolean, val direct: Direct?) : ConversationLink
}

/** A Channels-tab selection has a configurable destination. Explicit topic and feed actions bypass it. */
internal data class ChannelSelection(val channel: Channel, val unread: Boolean, val order: Setting.TopicOrder) : ConversationLink
internal data class UnreadSelection(val row: UnreadRow) : ConversationLink

private fun String.positiveId() = takeIf { all { it in '0'..'9' } }?.toLongOrNull()?.takeIf { it > 0 }

/** Recognize complete conversation narrows only. Never reinterpret a different realm's IDs. */
fun conversationLink(href: String, origin: String): ConversationLink? {
    val uri = runCatching { URI("$origin/").resolve(href) }.getOrNull() ?: return null
    if (!"${uri.scheme}://${uri.rawAuthority}".equals(origin, true) || uri.rawQuery != null ||
        uri.rawPath !in setOf("/", "/app/", "/app")) return null
    val parts = uri.rawFragment?.split('/') ?: return null
    val topics = parts.first() == "topics" && parts.size == 3 && parts[1] == "channel"
    if (!topics && (parts.first() != "narrow" || parts.size !in listOf(3, 5, 7))) return null
    val slug = parts[2].unescape()?.substringBefore('-') ?: return null
    val link = when (parts[1]) {
        "stream", "channel" -> {
            val id = slug.positiveId() ?: return null
            if (parts.size == 3) return ConversationLink.ChannelLink(id, null)
            if (parts[3] != "topic") return null
            ConversationLink.ChannelLink(id, parts[4].unescape() ?: return null)
        }
        "dm", "pm-with" -> {
            if (parts.size > 5) return null
            val ids = slug.split(',').map { it.positiveId() ?: return null }.toSet()
            ConversationLink.Direct(ids)
        }
        else -> return null
    }
    if (parts.size == (if (link is ConversationLink.Direct) 3 else 5)) return link
    val op = parts[parts.lastIndex - 1]
    if (op != "near" && op != "with") return null
    return ConversationLink.Anchored(parts.last().positiveId() ?: return null, op == "near", link as? ConversationLink.Direct)
}

data class LinkRequest(val link: ConversationLink, val problem: Problem? = null)

class ConversationLinks(private val client: ChatClient, private val scope: CoroutineScope,
                        private val policies: () -> Map<String, TopicVisibility>,
                        private val navigate: (Screen) -> Unit) {
    private val mutable = MutableStateFlow<LinkRequest?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    val origin = client.webOrigin

    fun url(message: Message) = "$origin/${message.fragment(client.me)}"
    fun url(screen: Screen, anchor: Long?) = when (screen) {
        is Screen.Topics -> "$origin/${screen.channel.fragment()}"
        is Screen.Timeline -> screen.channel?.let { "$origin/${it.fragment()}" }
        is Screen.Thread -> "$origin/${screen.chat.fragment(client.me, anchor)}"
        else -> null
    }

    fun cancel() {
        request?.cancel()
        mutable.value = null
    }

    fun open(link: ConversationLink) {
        cancel()
        mutable.value = LinkRequest(link)
        request = scope.launch {
            val screen = try { resolve(link) } catch (e: Exception) {
                ensureActive()
                mutable.value = LinkRequest(link, (e as? ChatFailure)?.problem ?: Problem.Server)
                return@launch
            }
            ensureActive()
            mutable.value = null
            navigate(screen)
        }
    }

    private suspend fun resolve(link: ConversationLink): Screen = when (link) {
        is UnreadSelection -> {
            val chat = client.messageConversation(link.row.last)
            if (chat.key != link.row.chat.key) throw ChatFailure(Problem.Forbidden)
            Screen.Thread(chat, firstUnread = true)
        }
        is ChannelSelection -> selectTopic(link)
        is ConversationLink.ChannelLink -> {
            val channel = client.channelInfo(link.id).channel
            if (link.topic == null) Screen.Topics(channel) else Screen.Thread(Conversation.Thread(channel, link.topic))
        }
        is ConversationLink.Direct -> {
            val people = client.people().associateBy { it.id } + (client.me.id to client.me)
            val participants = link.ids.map { people[it] ?: throw ChatFailure(Problem.Forbidden) }
            Screen.Thread(Conversation.Direct.of(participants, client.me))
        }
        is ConversationLink.Anchored -> {
            // A moved message may now be in a different topic or channel. Never cross into a DM
            // or change DM participants based on a mismatched anchor in an untrusted link.
            val chat = client.messageConversation(link.id)
            if (chat is Conversation.Direct) {
                if (link.direct == null || chat.people.map { it.id }.toSet() + client.me.id != link.direct.ids + client.me.id)
                    throw ChatFailure(Problem.Forbidden)
            } else if (link.direct != null) throw ChatFailure(Problem.Forbidden)
            Screen.Thread(chat, link.id.takeIf { link.highlight })
        }
    }

    private suspend fun selectTopic(selection: ChannelSelection): Screen {
        val channel = selection.channel
        val topics = client.topics(channel).orderedBy(selection.order)
            .map { Conversation.Thread(channel, it.name) }
        currentCoroutineContext().ensureActive()
        fun visible() = topics.filterNot { policies()[it.key] == TopicVisibility.Muted }
        if (selection.unread && visible().isNotEmpty()) {
            // A topic's newest message may already be read. Rank by the topic list, not by
            // the date of the newest unread message, and don't assume one page is complete.
            val feed = Feed.Results(Search("channel:${channel.id} is:unread"))
            val unread = mutableMapOf<String, Long>()
            var before: Long? = null
            while (true) {
                val page = client.messages(feed, before?.let(Position::Before) ?: Position.Latest, 250)
                currentCoroutineContext().ensureActive()
                for (message in page.messages.asReversed()) if (message.unread) unread[message.conversation.key] = message.id
                val candidates = visible()
                val next = page.messages.firstOrNull()?.id
                if (page.oldest || next == null || before != null && next >= before || candidates.firstOrNull()?.key in unread) {
                    candidates.firstOrNull { it.key in unread }?.let { return Screen.Thread(it, unread[it.key]) }
                    break
                }
                before = next
            }
        }
        return visible().firstOrNull()?.let { Screen.Thread(it) } ?: Screen.Timeline(channel)
    }
}
