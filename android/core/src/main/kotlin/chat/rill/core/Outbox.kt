package chat.rill.core

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** Only the UUID identifies this row. Its presentation has no usable server ID and
 * never enters pagination, read receipts, search results or offline history. */
data class Outgoing(val id: UUID, val preview: Message, val delivered: Long? = null) {
    override fun toString() = "Outgoing(redacted)"
}

/** Preserve order within one conversation, releasing the next send on either confirmation. */
internal class Outbox(private val drafts: LocalDrafts) {
    private class Entry(val key: String, var row: Outgoing, val confirmed: () -> Unit, val done: CompletableDeferred<Unit> = CompletableDeferred())
    private val entries = linkedMapOf<UUID, Entry>()

    fun display(state: Workspace): Workspace {
        if (entries.isEmpty()) return state
        val rows = entries.values.mapNotNull { entry ->
            val row = entry.row
            val chat = row.preview.conversation
            val include = when (val feed = state.feed) {
                is Feed.Chat -> entry.key == feed.conversation.key
                Feed.Recent -> true
                Feed.Directs -> chat is Conversation.Direct
                else -> false
            }
            row.takeIf { include && !chat.mutedDirect(state.mutedUsers) &&
                (row.delivered == null || state.messages.none { it.id == row.delivered }) }
        }
        return if (rows.isEmpty()) state else state.copy(outgoing = rows)
    }

    fun add(attempt: SendAttempt, preview: Message, confirmed: () -> Unit): Deferred<Unit>? {
        val key = preview.conversation.key
        val previous = entries.values.lastOrNull { it.key == key }?.done
        entries[attempt.id] = Entry(key, Outgoing(attempt.id, preview), confirmed)
        return previous
    }

    fun pending(attempt: SendAttempt) = entries[attempt.id]?.done?.isCompleted == false
    fun awaitingRow(attempt: SendAttempt) = entries[attempt.id]?.row?.delivered != null

    // A successful POST is not a rendered message. Keep its preview through a failed
    // refresh, and only retire receipts known when a matching snapshot started.
    fun snapshot(feed: Feed): Set<UUID> = entries.values.mapNotNullTo(mutableSetOf()) { entry ->
        val row = entry.row
        row.id.takeIf { row.delivered != null && when (feed) {
            is Feed.Chat -> entry.key == feed.conversation.key
            Feed.Recent -> true
            Feed.Directs -> row.preview.conversation is Conversation.Direct
            else -> false
        } }
    }

    fun retire(ids: Set<UUID>) { ids.forEach(entries::remove) }
    fun clearDelivered() { entries.values.removeAll { it.done.isCompleted } }

    fun finish(attempt: SendAttempt, failure: Problem?, sent: Long? = null): Boolean {
        val entry = entries[attempt.id] ?: return false
        if (entry.done.isCompleted) return false
        if (sent == null) entries.remove(attempt.id) else entry.row = entry.row.copy(delivered = sent)
        drafts.finish(entry.key, attempt, failure)
        if (failure == null) entry.confirmed()
        entry.done.complete(Unit)
        return true
    }

    fun confirm(arrival: MessageUpdate.New, awaitingHistory: Boolean): Boolean {
        val key = arrival.message.conversation.key
        val local = arrival.localId ?: return false
        val entry = entries.values.singleOrNull { it.key == key && it.row.id.toString() == local }
        if (entry?.row?.delivered != null) {
            if (entry.row.delivered != arrival.message.id) return false
            if (!awaitingHistory) entries.remove(entry.row.id)
            return true
        }
        // A dropped HTTP response may have already restored or parked an uncertain draft.
        val attempt = drafts.state.value.singleOrNull { it.chat.key == key && it.retry?.id?.toString() == local }?.retry ?: return false
        if (attempt.queue == null) return false
        if (entry == null) drafts.finish(key, attempt, null) else finish(attempt, null, arrival.message.id.takeIf { awaitingHistory })
        return true
    }
}
