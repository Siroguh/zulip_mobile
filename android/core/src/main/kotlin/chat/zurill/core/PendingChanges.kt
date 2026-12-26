package chat.zurill.core

/** Project unconfirmed changes onto every view. The cache and navigation stack always
 * hold server rows, so dropping an operation reveals even updates received mid-write. */
internal class PendingChanges {
    val confirmedReads = ConfirmedReads()
    private val reads = mutableSetOf<Long>()
    private var range = mutableSetOf<Long>()
    private class Mutation(var update: MessageUpdate?, val original: MessageWidget?, val widget: MessageWidget?, var stars: Int)
    private val mutations = mutableMapOf<Long, Mutation>()
    // Keep an acknowledged emoji locked until its HTTP request finishes. A null
    // update lets subsequent queue events win without accepting a duplicate tap.
    private class ReactionWrite(val change: MessageChange.React, var update: MessageUpdate.React?)
    private val reactions = mutableMapOf<Long, MutableList<ReactionWrite>>()
    private var content: ContentChange? = null
    private var unread: UnreadMark? = null
    private var earlierRead = false
    private var counters: CounterProjection? = null
    // Keep only the current projection, never the draft or the rest of the workspace.
    // An unread confirmation can be retired independently by the queue's unread index.
    private class Projection(val source: List<Message>, val awaiting: Set<Long>, val rows: List<Message>)
    private var projection: Projection? = null
    private class CounterProjection(val base: Change.Unreads, val read: Set<Long>, val range: Set<Long>, val add: UnreadMark?) {
        val result = base.adjust(when {
            range.isEmpty() -> read
            read.isEmpty() -> range
            else -> range + read
        }, add)
    }

    // Keep review revisions stable while unrelated state (e.g. the draft) changes.
    private fun counters(base: Change.Unreads?): Change.Unreads? {
        if (base == null || reads.isEmpty() && range.isEmpty() && unread == null) {
            counters = null
            return base
        }
        counters?.let { if (it.base === base && it.range === range && it.read == reads && it.add == unread) return it.result }
        return CounterProjection(base, reads.toSet(), range, unread).also { counters = it }.result
    }
    operator fun contains(id: Long) = id in mutations || id in reactions
    fun blocks(id: Long, change: MessageChange) = id in mutations || reactions[id]?.any {
        change !is MessageChange.React || it.change.emoji.sameReaction(change.emoji)
    } == true
    fun awaiting(id: Long, change: MessageChange.React) = reactions[id]?.any { it.change === change && it.update != null } == true
    fun awaiting(change: ContentChange) = content === change
    fun revokeReactions() {
        projection = null
        reactions.clear()
    }
    val starring get() = mutations.values.any { (it.update as? MessageUpdate.Flags)?.flag == MessageUpdate.Flag.Starred }
    var topic: ConfiguredTopic? = null

    fun start(message: Message, change: MessageChange, me: Long, updated: MessageWidget?, replacement: ContentChange?) {
        projection = null
        if (change is MessageChange.React) {
            val update = MessageUpdate.React(message.id, Reaction(change.emoji, me), change.add)
            reactions.getOrPut(message.id) { mutableListOf() }.add(ReactionWrite(change, update))
            return
        }
        fun flag(flag: MessageUpdate.Flag, enabled: Boolean) = MessageUpdate.Flags(setOf(message.id), flag, enabled)
        val update = when (change) {
            is MessageChange.Star -> flag(MessageUpdate.Flag.Starred, change.enabled)
            is MessageChange.Collapse -> flag(MessageUpdate.Flag.Collapsed, change.enabled)
            is MessageChange.HidePreviews -> flag(MessageUpdate.Flag.HidePreviews, change.enabled)
            MessageChange.Unread -> flag(MessageUpdate.Flag.Read, false)
            else -> null
        }
        val delta = if (change !is MessageChange.Star || message.starred == change.enabled) 0 else if (change.enabled) 1 else -1
        mutations[message.id] = Mutation(update, message.widget, updated, delta)
        if (change == MessageChange.Unread) {
            unread = UnreadMark(message)
            earlierRead = message.id in reads || message.id in confirmedReads
        }
        if (replacement != null) content = replacement
    }

    fun finish(id: Long, change: MessageChange? = null): MessageUpdate? {
        projection = null
        if (change is MessageChange.React) {
            val writes = reactions[id] ?: return null
            val write = writes.find { it.change === change } ?: return null
            writes.remove(write)
            if (writes.isEmpty()) reactions.remove(id)
            return write.update
        }
        if (content?.id == id) content = null
        if (unread?.id == id) unread = null
        return mutations.remove(id)?.update
    }

    fun relocated(updates: List<LinkUpdate>) {
        projection = null
        updates.forEach(confirmedReads::relocated)
        if (range.isNotEmpty()) for (update in updates) {
            if (update.deleted || update.channel != null || update.topic != null) excludeFromRange(update.ids)
        }
        val id = unread?.id ?: return
        if (updates.any { (it.deleted || it.channel != null || it.topic != null) && id in it.ids }) {
            unread = null
            mutations[id]?.update = null
        }
    }
    fun confirmedStars(id: Long, count: Int?) = count?.let { (it + (mutations[id]?.stars ?: 0)).coerceAtLeast(0) }
    fun receiveStars(updates: List<MessageUpdate>?) {
        // A standalone account total has no per-message attribution. Prefer that snapshot.
        val flags = updates?.filterIsInstance<MessageUpdate.Flags>()?.filter { it.flag == MessageUpdate.Flag.Starred }
        for ((id, item) in mutations) if (updates == null || flags.orEmpty().any { it.all || id in it.ids } ||
            updates.any { it is MessageUpdate.Delete && id in it.ids || it is MessageUpdate.Edit && it.id == id } ||
            flags.isNullOrEmpty() && updates.none { it is MessageUpdate.Edit || it is MessageUpdate.Delete }) item.stars = 0
    }
    fun read(ids: List<Long>) {
        if (reads.addAll(ids)) projection = null
    }
    fun finishRead(ids: List<Long>): Set<Long> {
        val removed = ids.filterTo(mutableSetOf()) { reads.remove(it) }
        if (removed.isNotEmpty()) projection = null
        return removed
    }
    fun readRange(selection: RangeReads) {
        range = selection.ids
        projection = null
    }
    fun finishRange(): Set<Long> = range.also { range = mutableSetOf(); projection = null }
    private fun excludeFromRange(ids: Collection<Long>) {
        if (range.isNotEmpty() && range.removeAll(ids.toSet())) counters = null
    }

    fun receive(updates: List<MessageUpdate>) {
        if (updates.isNotEmpty()) projection = null
        for (event in updates) {
            if (event is MessageUpdate.Delete) {
                event.ids.forEach(reactions::remove)
                reads.removeAll(event.ids)
                excludeFromRange(event.ids)
                unread = unread?.takeUnless { it.id in event.ids }
                content = content?.takeUnless { it.id in event.ids }
                for ((id, item) in mutations) if (id in event.ids) {
                    item.update = null
                    item.stars = 0
                }
            } else if (event is MessageUpdate.Edit) {
                val edited = content?.id
                if (edited != null && (edited == event.id && !event.renderingOnly || event.move?.ids?.contains(edited) == true)) content = null
                val item = mutations[event.id] ?: continue
                val flag = item.update as? MessageUpdate.Flags ?: continue
                val enabled = when (flag.flag) {
                    MessageUpdate.Flag.Read -> !event.flags.unread
                    MessageUpdate.Flag.Starred -> event.flags.starred
                    MessageUpdate.Flag.Collapsed -> event.flags.collapsed
                    MessageUpdate.Flag.HidePreviews -> event.flags.previewsHidden
                }
                if (flag.enabled == enabled) {
                    item.update = null
                    item.stars = 0
                    if (unread?.id == event.id) unread = null
                }
            } else if (event is MessageUpdate.Flags) {
                if (event.flag == MessageUpdate.Flag.Read) {
                    confirmedReads.receive(event)
                    if (event.all) reads.clear() else reads.removeAll(event.ids)
                    if (event.all) finishRange() else excludeFromRange(event.ids)
                }
                for ((id, item) in mutations) {
                    if ((item.update as? MessageUpdate.Flags)?.flag != event.flag || !event.all && id !in event.ids) continue
                    if (unread?.id == id) {
                        if (earlierRead && event.enabled) {
                            earlierRead = false
                            continue
                        }
                        unread = null
                    }
                    item.update = null
                    item.stars = 0
                }
            } else if (event is MessageUpdate.React) {
                val writes = reactions[event.id] ?: continue
                for (write in writes) {
                    // The preceding tap's opposite event may arrive after its HTTP response.
                    if (write.change.add == event.add && write.update?.reaction?.userId == event.reaction.userId &&
                        write.change.emoji.sameReaction(event.reaction.emoji))
                        write.update = null
                }
            }
        }
    }

    private fun project(source: List<Message>): List<Message> {
        val awaiting = confirmedReads.awaitingUnread
        projection?.let { if (it.source === source && it.awaiting == awaiting) return it.rows }
        fun change(message: Message): Message? {
            val edit = content
            val original = if (edit == null) message else edit.apply(message) ?: return null
            var row = when {
                original.id in reads || original.id in range -> original.withMetadata(unread = false)
                !original.unread && original.id in awaiting -> original.withMetadata(unread = true)
                else -> original
            }
            reactions[row.id]?.forEach { write -> write.update?.let { row = row.apply(it) } }
            val item = mutations[row.id] ?: return row
            item.update?.let { row = row.apply(it) }
            if (item.widget != null && row.widget == item.original) row = row.copy(widget = item.widget)
            return row
        }
        val single = if (reads.size + range.size + mutations.size + reactions.size + awaiting.size == 1) {
            reads.firstOrNull() ?: range.firstOrNull() ?: mutations.keys.firstOrNull() ?: reactions.keys.firstOrNull() ?: awaiting.first()
        } else null
        val rows = if (single != null) source.replacing(single, ::change) else source.replacingEach(::change)
        projection = Projection(source, awaiting.toSet(), rows)
        return rows
    }

    fun display(state: Workspace): Workspace {
        val base = topic?.let { state.copy(topicSettings = state.topicSettings.apply(listOf(it))) } ?: state
        val counts = counters(base.unreads)
        if (reads.isEmpty() && range.isEmpty() && mutations.isEmpty() && reactions.isEmpty() && confirmedReads.awaitingUnread.isEmpty()) {
            projection = null
            return base
        }
        val rows = project(base.messages)
        val stars = base.starCount?.let { (it + mutations.values.sumOf { item -> item.stars }).coerceAtLeast(0) }
        val removedLast = rows.isEmpty() && base.messages.isNotEmpty()
        return base.copy(messages = rows, more = base.more && !removedLast, newer = base.newer && !removedLast,
            unreads = counts, updating = mutations.keys + reactions.keys, starCount = stars, starring = starring,
            reactionPicker = base.reactionPicker?.let { picker ->
                picker.copy(pending = reactions[picker.target.id].orEmpty().mapTo(mutableSetOf()) { it.change.emoji })
            })
    }
}
