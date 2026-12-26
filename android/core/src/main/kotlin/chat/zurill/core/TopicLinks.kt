package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class TopicReference(val chat: Conversation.Thread, val link: ConversationLink) {
    val message get() = (link as? ConversationLink.Anchored)?.takeIf { it.highlight }?.id
}

data class TopicConnections(val outgoing: List<TopicReference>, val incoming: List<TopicReference>) {
    val empty get() = outgoing.isEmpty() && incoming.isEmpty()
}

/** An edit affects the anchor's body only; a simultaneous move can affect many more messages. */
data class LinkUpdate(val ids: List<Long>, val channel: Long? = null, val topic: String? = null,
                      val edited: Long? = null, val deleted: Boolean = false)

/** Per-workspace index of loaded messages. Retain locations and validated destinations, never bodies.
 * Resolve both ends against current memberships and mutes only when a topic menu is open. */
class TopicLinks internal constructor(private val origin: String) {
    private data class Location(val channel: Long, val topic: String) {
        val key get() = topicKey(channel, topic)
        fun chat(state: Workspace) = state.subscriptions[channel]?.let { Conversation.Thread(it.channel, topic) }
    }
    private data class Target(val hint: Location, val anchor: ConversationLink.Anchored?)
    private data class Row(val location: Location?, val sender: Long?, val targets: List<Target>, val deleted: Boolean = false)
    private val rows = linkedMapOf<Long, Row>()
    private val mutable = MutableStateFlow(0L)
    val revision = mutable.asStateFlow()
    private var generation = 0L

    /** Never substitute a moved or unverified anchor's hint for the actual destination. */
    internal fun shortcut(href: String, state: Workspace, level: Int): String? {
        val link = parseLink(href, origin) ?: return null
        val base = link.base as? ConversationLink.ChannelLink ?: return null
        val channel = state.subscriptions[base.id]?.channel ?: return null
        // A numeric or misleading slug must not expose the name of a private channel.
        if (channel.private && link.operand != "${channel.id}-${channel.name.replace(' ', '-')}") return null
        val topic = base.topic
        if (topic != null && (topic.codePointCount(0, topic.length) > state.topicRules.limit || state.topicRules.canonical(topic) != topic)) return null
        val anchor = link.anchor
        if (anchor != null) {
            val row = rows[anchor.id] ?: return null
            if (topic == null || row.deleted || row.location?.key != topicKey(base.id, topic) || !anchor.highlight && level < 347) return null
        }
        return channel.shortLink(topic, anchor?.takeIf { it.highlight }?.id, level)
    }

    private fun targets(message: Message): List<Target> {
        if (message.collapsed || message.widget != null || "#narrow/" !in message.html) return emptyList()
        val body = if (message.match == null) message.body else MessageBody(message.html)
        return body.visibleLinks().mapNotNull { href ->
            val link = parseLink(href, origin) ?: return@mapNotNull null
            val base = link.base as? ConversationLink.ChannelLink ?: return@mapNotNull null
            Target(Location(base.id, base.topic ?: return@mapNotNull null), link.anchor)
        }
    }

    internal suspend fun load(fetch: suspend () -> Page): Page {
        val started = generation
        val page = fetch()
        currentCoroutineContext().ensureActive()
        if (started != generation || page.messages.isEmpty()) return page
        // A wide search can contain hundreds of rich posts. Parse only candidates, off the UI thread.
        val candidates = page.messages.filter { it.conversation is Conversation.Thread && "#narrow/" in it.html }
        val targets = if (candidates.isEmpty()) emptyMap() else withContext(Dispatchers.Default) {
            candidates.associate { ensureActive(); it.id to targets(it) }
        }
        if (started != generation) return page
        for (message in page.messages) {
            val chat = message.conversation as? Conversation.Thread
            rows.remove(message.id)
            rows[message.id] = Row(chat?.let { Location(it.channel.id, it.topic) }, message.sender.id, targets[message.id].orEmpty())
        }
        publish()
        return page
    }

    private fun publish() {
        while (rows.size > 5000) rows.remove(rows.keys.first())
        mutable.value++
    }

    internal fun clear() {
        generation++
        rows.clear()
        publish()
    }

    internal fun apply(updates: List<LinkUpdate>) {
        generation++
        for (update in updates) for (id in update.ids) {
            val old = rows[id]
            val channel = update.channel ?: old?.location?.channel
            val topic = update.topic ?: old?.location?.topic
            if (old == null && !update.deleted && (channel == null || topic == null)) continue
            val location = if (channel != null && topic != null) Location(channel, topic) else null
            val targets = if (update.deleted || update.edited == id) emptyList() else old?.targets.orEmpty()
            rows[id] = Row(location, old?.sender, targets, update.deleted)
        }
        publish()
    }

    internal fun move(move: Move) {
        val ids = rows.filter { (id, row) -> row.location?.key == move.from.key && when (move.range) {
            MoveRange.One -> id == move.messageId
            MoveRange.FromHere -> id >= move.messageId
            MoveRange.EntireTopic -> true
        } }.keys.toList()
        apply(listOf(LinkUpdate(ids, move.to.channel.id, move.to.topic)))
    }

    internal fun delete(chat: Conversation.Thread) {
        apply(listOf(LinkUpdate(rows.filterValues { it.location?.key == chat.key }.keys.toList(), deleted = true)))
    }

    fun connections(chat: Conversation.Thread, state: Workspace): TopicConnections {
        val outgoing = linkedMapOf<Pair<String, Long?>, TopicReference>()
        val incoming = linkedMapOf<String, TopicReference>()
        if (!state.mutesLoaded || state.subscriptions[chat.channel.id]?.channel != chat.channel) return TopicConnections(emptyList(), emptyList())
        val key = chat.key
        for ((id, row) in rows.filterValues { it.targets.isNotEmpty() }.toSortedMap()) {
            if (row.sender in state.mutedUsers) continue
            val source = row.location?.chat(state) ?: continue
            for (target in row.targets) {
                val anchor = target.anchor
                val known = anchor?.let { rows[it.id] }
                if (known != null && !known.deleted && known.location == null) continue // A forged anchor points to a DM.
                if (anchor?.highlight == true && (known?.deleted == true || known?.sender in state.mutedUsers)) continue
                val location = known?.location ?: target.hint
                val to = location.chat(state) ?: continue
                if (source.key == to.key) continue
                if (source.key == key) {
                    val link = anchor?.takeUnless { known?.deleted == true } ?: ConversationLink.ChannelLink(location.channel, location.topic)
                    val item = TopicReference(to, link)
                    outgoing.putIfAbsent(to.key to item.message, item)
                } else if (to.key == key) {
                    incoming.putIfAbsent(source.key, TopicReference(source, ConversationLink.Anchored(id, true, null)))
                }
            }
        }
        return TopicConnections(outgoing.values.toList(), incoming.values.toList())
    }
}
