package chat.zurill.core

/** Personal flags on an edit describe only the primary message, even for a bulk move. */
data class MessageFlags(val unread: Boolean, val starred: Boolean, val mentioned: Boolean, val wildcardMentioned: Boolean,
                        val alerted: Boolean, val collapsed: Boolean, val previewsHidden: Boolean) {
    constructor(row: Message) : this(row.unread, row.starred, row.mentioned, row.wildcardMentioned, row.alerted,
        row.collapsed, row.previewsHidden)
}

data class MessageMoveUpdate(val ids: Set<Long>, val fromChannel: Long, val fromTopic: String, val toChannel: Long,
                             val topic: String, val urls: List<TopicUrl>?, val channel: Channel? = null,
                             val rows: Map<Long, Message> = emptyMap()) {
    val source = topicKey(fromChannel, fromTopic)
    val destination = channel?.takeIf { it.id == toChannel }?.let { Conversation.Thread(it, topic) }
    val moved = fromChannel != toChannel || destination?.copy(topic = fromTopic)?.toggleResolved()?.topic != topic
    override fun toString() = "MessageMoveUpdate(count=${ids.size})"
}

internal fun MessageUpdate.Edit.applyTo(row: Message): Message? {
    val primary = row.id == id
    val relocation = move?.takeIf { row.id in it.ids }
    if (!primary && relocation == null) return row
    val chat = if (relocation == null) row.conversation else {
        val old = row.conversation as? Conversation.Thread ?: return null
        val target = relocation.destination ?: return null
        // A concurrent GET may already include the move. Never transplant unrelated content.
        if (old.key != relocation.source && old.key != target.key) return null
        target
    }
    val next = row.copy(conversation = chat, moved = row.moved || relocation?.moved == true,
        topicUrls = relocation?.urls ?: row.topicUrls, match = null)
    if (!primary) return if (next == row) row else next
    return next.copy(html = html ?: row.html, action = action ?: row.action, avatar = row.avatar.takeUnless { action == false },
        edited = row.edited || html != null && !renderingOnly,
        unread = flags.unread, starred = flags.starred, mentioned = flags.mentioned, wildcardMentioned = flags.wildcardMentioned,
        alerted = flags.alerted, collapsed = flags.collapsed, previewsHidden = flags.previewsHidden).let { if (it == row) row else it }
}

internal fun List<MessageUpdate>.changesTopics() = any {
    it is MessageUpdate.Delete || it is MessageUpdate.Edit && it.move != null
}

internal fun List<MessageUpdate>.hasRevisions() = any { it is MessageUpdate.Delete || it is MessageUpdate.Edit }

/** An unverified move must remove the source row. Only views which could
 * include the destination need an authoritative refresh. */
internal fun Feed.needsDestination(updates: List<MessageUpdate>) = updates.any { update ->
    val move = (update as? MessageUpdate.Edit)?.move ?: return@any false
    move.destination == null && when (this) {
        Feed.Recent, is Feed.Results -> true
        Feed.Directs -> false
        is Feed.ChannelHistory -> channel.id == move.toChannel
        is Feed.Chat -> conversation.key == topicKey(move.toChannel, move.topic)
    }
}

/** Resolve a move once for all windows, before changing any of them. A destination can
 * receive an already loaded message even when its source window is closed. Replay prior
 * mutations on that row first; never transfer search highlighting or optimistic state. */
internal fun List<MessageUpdate>.resolveMoves(subscriptions: Map<Long, Subscription>, find: (Long) -> Message?): List<MessageUpdate> {
    if (none { it is MessageUpdate.Edit && it.move != null }) return this
    val known = mutableMapOf<Long, Message>()
    for (update in this) if (update is MessageUpdate.Edit) update.move?.ids?.forEach { id ->
        find(id)?.let { known[id] = if (it.match == null) it else it.copy(match = null) }
    }
    return map { update ->
        when (update) {
            is MessageUpdate.New -> known.putIfAbsent(update.message.id, update.message)
            is MessageUpdate.Delete -> update.ids.forEach(known::remove)
            is MessageUpdate.Edit -> {
                val move = update.move
                if (move == null) known[update.id]?.let { known[update.id] = it.apply(update) }
                else {
                    val channel = subscriptions[move.toChannel]?.channel ?: if (move.fromChannel == move.toChannel)
                        move.ids.firstNotNullOfOrNull { (known[it]?.conversation as? Conversation.Thread)?.channel }
                            ?.takeIf { it.id == move.toChannel } else null
                    val target = move.copy(channel = channel)
                    val resolved = update.copy(move = target)
                    val rows = mutableMapOf<Long, Message>()
                    for (id in move.ids) {
                        val old = known.remove(id) ?: continue
                        val next = resolved.applyTo(old) ?: continue
                        known[id] = next
                        rows[id] = next
                    }
                    return@map resolved.copy(move = target.copy(rows = rows))
                }
            }
            else -> known.replaceAll { _, row -> row.apply(update) }
        }
        update
    }
}
