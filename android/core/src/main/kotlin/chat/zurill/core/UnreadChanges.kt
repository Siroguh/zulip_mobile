package chat.zurill.core

internal data class UnreadMark(val id: Long, val chat: Conversation, val mentioned: Boolean) {
    constructor(message: Message) : this(message.id, message.conversation, message.mentioned || message.wildcardMentioned)
    fun row() = UnreadRevision(listOf(id), if (mentioned) setOf(id) else emptySet()).row(chat)
}

/** Messages can be read in several conversations at once. There is only one explicit
 * mark-unread at a time; it takes precedence over an earlier automatic read. */
internal fun Change.Unreads.adjust(read: Set<Long>, add: UnreadMark?): Change.Unreads {
    if (read.isEmpty() && add == null) return this
    val next = rows.mapNotNullTo(mutableListOf()) { row ->
        val insert = add?.takeIf { it.chat.key == row.chat.key }
        when {
            insert == null && read.isEmpty() -> row
            insert == null && row.count == 1 && row.first !in read -> row
            row.revision != null -> row.revision.adjust(row, read, insert)
            row.count == 1 && row.first in read && insert == null -> null
            else -> row // A summary alone cannot identify the next unread message.
        }
    }
    if (add != null && add.chat.key !in byConversation) next.add(add.row())
    if (next == rows) return this
    next.sortByDescending { it.last }
    return copy(rows = next)
}

/** HTTP can finish before the poll containing its read event. Intervening deliveries
 * still carry the old queue membership. Keep only the differences until caught up. */
internal class ConfirmedReads {
    private val read = mutableSetOf<Long>()
    private val unread = mutableMapOf<Long, UnreadMark>()
    private val precedingRead = mutableSetOf<Long>()
    val awaitingUnread get() = unread.keys

    fun confirm(base: Change.Unreads, ids: Set<Long>, add: UnreadMark?): Change.Unreads {
        val result = base.adjust(if (add == null) ids else emptySet(), add)
        if (add != null) {
            if (read.remove(add.id)) precedingRead.add(add.id)
            if (result !== base) unread[add.id] = add
        } else {
            precedingRead.removeAll(ids)
            ids.forEach(unread::remove)
            if (result !== base) read.addAll(ids)
        }
        return result
    }

    operator fun contains(id: Long) = id in read

    fun receive(event: MessageUpdate.Flags) {
        if (event.all) clear() else {
            read.removeAll(event.ids)
            for (id in event.ids) {
                // Both HTTP requests may have finished before the first event arrived.
                if (precedingRead.remove(id) && event.enabled) continue
                unread.remove(id)
            }
        }
    }

    fun relocated(update: LinkUpdate) {
        if (update.deleted || update.channel != null || update.topic != null) {
            update.ids.forEach(unread::remove)
            update.ids.forEach(precedingRead::remove)
        }
        if (update.deleted) update.ids.forEach(read::remove)
    }

    fun reconcile(snapshot: Change.Unreads): Change.Unreads {
        if (read.isEmpty() && unread.isEmpty()) return snapshot
        val remaining = mutableSetOf<Long>()
        if (read.isNotEmpty()) for (row in snapshot.rows) {
            if (row.count == 1 && row.first in read) remaining.add(row.first)
            else row.revision?.collectMatching(read, remaining)
        }
        read.retainAll(remaining)
        unread.values.removeAll { mark ->
            val row = snapshot.byConversation[mark.chat.key]
            mark.id !in precedingRead && row != null && (mark.id == row.first || mark.id == row.last || row.revision?.contains(mark.id) == true)
        }
        var result = snapshot.adjust(read, null)
        for (mark in unread.values) result = result.adjust(emptySet(), mark)
        return result
    }

    fun clear() {
        read.clear()
        unread.clear()
        precedingRead.clear()
    }
}
