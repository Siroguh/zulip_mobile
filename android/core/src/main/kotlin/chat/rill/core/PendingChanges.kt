package chat.rill.core

/** Project unconfirmed changes onto every view. The cache and navigation stack always
 * hold server rows, so dropping an operation reveals even updates received mid-write. */
internal class PendingChanges {
    private val reads = mutableSetOf<Long>()
    private class Mutation(var update: MessageUpdate?, val original: MessageWidget?, val widget: MessageWidget?, var stars: Int)
    private val mutations = mutableMapOf<Long, Mutation>()
    private var content: ContentChange? = null
    operator fun contains(id: Long) = id in mutations
    val starring get() = mutations.values.any { (it.update as? MessageUpdate.Flags)?.flag == MessageUpdate.Flag.Starred }
    var topic: ConfiguredTopic? = null

    fun start(message: Message, change: MessageChange, me: Long, updated: MessageWidget?, replacement: ContentChange?) {
        fun flag(flag: MessageUpdate.Flag, enabled: Boolean) = MessageUpdate.Flags(setOf(message.id), flag, enabled)
        val update = when (change) {
            is MessageChange.Star -> flag(MessageUpdate.Flag.Starred, change.enabled)
            is MessageChange.Collapse -> flag(MessageUpdate.Flag.Collapsed, change.enabled)
            is MessageChange.HidePreviews -> flag(MessageUpdate.Flag.HidePreviews, change.enabled)
            is MessageChange.React -> MessageUpdate.React(message.id, Reaction(change.emoji, me), change.add)
            MessageChange.Unread -> flag(MessageUpdate.Flag.Read, false)
            else -> null
        }
        val delta = if (change !is MessageChange.Star || message.starred == change.enabled) 0 else if (change.enabled) 1 else -1
        mutations[message.id] = Mutation(update, message.widget, updated, delta)
        if (replacement != null) content = replacement
    }

    fun finish(id: Long): MessageUpdate? {
        if (content?.id == id) content = null
        return mutations.remove(id)?.update
    }
    fun confirmedStars(id: Long, count: Int?) = count?.let { (it + (mutations[id]?.stars ?: 0)).coerceAtLeast(0) }
    fun receiveStars(updates: List<MessageUpdate>?) {
        // A standalone account total has no per-message attribution. Prefer that snapshot.
        val flags = updates?.filterIsInstance<MessageUpdate.Flags>()?.filter { it.flag == MessageUpdate.Flag.Starred }
        for ((id, item) in mutations) if (flags.isNullOrEmpty() || flags.any { it.all || id in it.ids }) item.stars = 0
    }
    fun read(ids: List<Long>) { reads.addAll(ids) }
    fun finishRead(ids: List<Long>): Set<Long> = ids.filterTo(mutableSetOf()) { reads.remove(it) }

    fun receive(updates: List<MessageUpdate>) {
        for (event in updates) {
            if (event is MessageUpdate.Flags) {
                if (event.flag == MessageUpdate.Flag.Read) {
                    if (event.all) reads.clear() else reads.removeAll(event.ids)
                }
                for ((id, item) in mutations) {
                    if ((item.update as? MessageUpdate.Flags)?.flag != event.flag || !event.all && id !in event.ids) continue
                    item.update = null
                    item.stars = 0
                }
            } else if (event is MessageUpdate.React) {
                val item = mutations[event.id] ?: continue
                val change = item.update as? MessageUpdate.React ?: continue
                if (change.reaction.userId == event.reaction.userId && change.reaction.emoji.key == event.reaction.emoji.key)
                    item.update = null
            }
        }
    }

    fun display(state: Workspace): Workspace {
        val projected = content?.apply(state) ?: state
        val base = topic?.let { projected.copy(topicSettings = projected.topicSettings.apply(listOf(it))) } ?: projected
        if (reads.isEmpty() && mutations.isEmpty()) return base
        val rows = base.messages.map { original ->
            var row = if (original.unread && original.id in reads) original.copy(unread = false) else original
            val item = mutations[row.id] ?: return@map row
            item.update?.let { row = row.apply(it) }
            if (item.widget != null && row.widget == item.original) row = row.copy(widget = item.widget)
            row
        }
        val stars = base.starCount?.let { (it + mutations.values.sumOf { item -> item.stars }).coerceAtLeast(0) }
        return base.copy(messages = rows, updating = mutations.keys.toSet(), starCount = stars, starring = starring)
    }
}
