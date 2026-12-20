package chat.rill.core

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred

/** Local rows never enter pagination, read receipts, search, sharing, or the offline copy. */
data class Outgoing(val id: UUID, val text: String, val delivered: Long? = null) {
    override fun toString() = "Outgoing(redacted)"
}

/** Preserve order within one conversation, releasing the next send on either confirmation. */
internal class Outbox(private val drafts: LocalDrafts) {
    private class Entry(val key: String, var row: Outgoing, val confirmed: () -> Unit, val done: CompletableDeferred<Unit> = CompletableDeferred())
    private val entries = linkedMapOf<UUID, Entry>()

    fun rows(key: String?) = entries.values.filter { it.key == key }.map { it.row }
    fun add(key: String, attempt: SendAttempt, text: String, confirmed: () -> Unit): Deferred<Unit>? {
        val previous = entries.values.lastOrNull { it.key == key }?.done
        entries[attempt.id] = Entry(key, Outgoing(attempt.id, text), confirmed)
        return previous
    }

    fun pending(attempt: SendAttempt) = entries[attempt.id]?.done?.isCompleted == false
    fun awaitingRow(attempt: SendAttempt) = entries[attempt.id]?.row?.delivered != null
    fun remove(attempt: SendAttempt) = entries.remove(attempt.id) != null

    fun finish(attempt: SendAttempt, failure: Problem?, sent: Long? = null): Boolean {
        val entry = entries[attempt.id] ?: return false
        if (sent == null) entries.remove(attempt.id) else entry.row = entry.row.copy(delivered = sent)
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
            if (entry.row.delivered != arrival.message.id) return false
            entries.remove(entry.row.id)
            return true
        }
        // A dropped HTTP response may have already restored or parked an uncertain draft.
        val attempt = drafts.state.value.singleOrNull { it.chat.key == key && it.retry?.id?.toString() == local }?.retry ?: return false
        if (attempt.queue == null) return false
        if (entry == null) drafts.finish(key, attempt, null) else finish(attempt, null)
        return true
    }
}
