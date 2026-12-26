package chat.zurill.core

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
    private class Entry(val key: String, var row: Outgoing, val confirmed: () -> Unit) {
        val done = CompletableDeferred<Unit>()
        var echoed = false
    }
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
    fun awaitingRow(attempt: SendAttempt) = entries[attempt.id]?.let { !it.echoed && it.row.delivered != null } == true

    // Only settle receipts known when a matching snapshot started. A replica can
    // report found_newest while still returning a page older than the accepted ID.
    fun snapshot(feed: Feed): Set<UUID> = entries.values.mapNotNullTo(mutableSetOf()) { entry ->
        val row = entry.row
        row.id.takeIf { row.delivered != null && when (feed) {
            is Feed.Chat -> entry.key == feed.conversation.key
            Feed.Recent -> true
            Feed.Directs -> row.preview.conversation is Conversation.Direct
            else -> false
        } }
    }

    fun reconcile(ids: Set<UUID>, page: Page) {
        if (ids.isEmpty()) return
        val oldest = page.messages.firstOrNull()?.id ?: return
        for (id in ids) {
            val sent = entries[id]?.row?.delivered ?: continue
            // An unrelated higher ID in Recent is not confirmation. A reply that
            // has scrolled out of a full window must not be pinned at its end.
            if (sent < oldest && !page.oldest || page.messages.any { it.id == sent }) entries.remove(id)
        }
    }

    fun rendered(arrivals: List<MessageUpdate.New>) {
        if (entries.isEmpty() || arrivals.isEmpty()) return
        val ids = arrivals.mapTo(mutableSetOf()) { it.message.id }
        entries.values.removeAll { it.row.delivered in ids }
    }

    fun changed(updates: List<LinkUpdate>): Boolean {
        if (entries.isEmpty()) return false
        // A later edit, move, collapse or deletion supersedes the original preview,
        // even if both notifications arrived in the same poll and reloading fails.
        val before = entries.size
        for (update in updates) entries.values.removeAll { it.row.delivered in update.ids }
        return before != entries.size
    }

    fun clearDelivered() { entries.values.removeAll { it.done.isCompleted } }

    fun finish(attempt: SendAttempt, failure: Problem?, sent: Long? = null): Boolean {
        val entry = entries[attempt.id] ?: return false
        if (entry.done.isCompleted) return false
        if (sent == null) entries.remove(attempt.id) else {
            entry.row = entry.row.copy(delivered = sent)
            // Bound confirmed previews across conversations that are never revisited.
            val delivered = entries.values.filter { it.row.delivered != null }
            if (delivered.size > 50) entries.remove(delivered.first().row.id)
        }
        drafts.finish(entry.key, attempt, failure)
        if (failure == null) entry.confirmed()
        entry.done.complete(Unit)
        return true
    }

    fun confirm(arrival: MessageUpdate.New): Boolean {
        val key = arrival.message.conversation.key
        val local = arrival.localId ?: return false
        val entry = entries.values.singleOrNull { it.key == key && it.row.id.toString() == local }
        if (entry?.row?.delivered != null) {
            if (entry.row.delivered != arrival.message.id || entry.echoed) return false
            entry.echoed = true
            return true
        }
        // A dropped HTTP response may have already restored or parked an uncertain draft.
        val attempt = drafts.state.value.singleOrNull { it.chat.key == key && it.retry?.id?.toString() == local }?.retry ?: return false
        if (attempt.queue == null) return false
        if (entry == null) drafts.finish(key, attempt, null) else {
            entry.echoed = true
            finish(attempt, null, arrival.message.id)
        }
        return true
    }
}
