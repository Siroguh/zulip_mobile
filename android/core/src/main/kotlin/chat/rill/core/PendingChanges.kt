package chat.rill.core

/** Project unconfirmed changes onto every view. The cache and navigation stack always
 * hold server rows, so dropping an operation reveals even updates received mid-write. */
internal class PendingChanges {
    private val reads = mutableSetOf<Long>()
    private var mutation: MessageUpdate? = null
    private var widget: Pair<Message, MessageWidget>? = null
    var topic: ConfiguredTopic? = null

    fun start(message: Message, change: MessageChange, me: Long, updated: MessageWidget?) {
        fun flag(flag: MessageUpdate.Flag, enabled: Boolean) = MessageUpdate.Flags(setOf(message.id), flag, enabled)
        mutation = when (change) {
            is MessageChange.Star -> flag(MessageUpdate.Flag.Starred, change.enabled)
            is MessageChange.Collapse -> flag(MessageUpdate.Flag.Collapsed, change.enabled)
            is MessageChange.HidePreviews -> flag(MessageUpdate.Flag.HidePreviews, change.enabled)
            is MessageChange.React -> MessageUpdate.React(message.id, Reaction(change.emoji, me), change.add)
            MessageChange.Unread -> flag(MessageUpdate.Flag.Read, false)
            else -> null
        }
        widget = updated?.let { message to it }
    }

    fun finish(): MessageUpdate? = mutation.also { mutation = null; widget = null }
    fun read(ids: List<Long>) { reads.addAll(ids) }
    fun finishRead(ids: List<Long>): Set<Long> = ids.filterTo(mutableSetOf()) { reads.remove(it) }

    fun receive(updates: List<MessageUpdate>) {
        for (event in updates) {
            val change = mutation
            if (event is MessageUpdate.Flags) {
                if (event.flag == MessageUpdate.Flag.Read) {
                    if (event.all) reads.clear() else reads.removeAll(event.ids)
                }
                if (change is MessageUpdate.Flags && event.flag == change.flag && (event.all || change.ids.any { it in event.ids }))
                    mutation = null
            } else if (event is MessageUpdate.React && change is MessageUpdate.React && change.id == event.id &&
                change.reaction.userId == event.reaction.userId && change.reaction.emoji.key == event.reaction.emoji.key) mutation = null
        }
    }

    fun display(state: Workspace): Workspace {
        val base = topic?.let { state.copy(topicSettings = state.topicSettings.apply(listOf(it))) } ?: state
        val update = mutation
        val item = widget
        if (reads.isEmpty() && update == null && item == null) return base
        val rows = base.messages.map { original ->
            var row = if (original.unread && original.id in reads) original.copy(unread = false) else original
            if (update != null) row = row.apply(update)
            if (item != null && item.first.id == row.id && row.widget == item.first.widget) row = row.copy(widget = item.second)
            row
        }
        return base.copy(messages = rows)
    }
}
