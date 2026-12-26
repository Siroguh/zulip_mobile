package chat.zurill.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Owned by one open library. Select all captures the rows on screen, never a future list. */
class DraftSelection internal constructor(val entries: Map<Long, SavedText.Draft>, val deleting: Boolean = false) {
    internal fun includes(id: Long?, chat: Conversation) = if (id != null) id in entries
        else entries.values.any { it.to?.key == chat.key }
}

data class DraftRemoval(val confirmed: Int, val total: Int)

internal fun Map<Long, SavedText.Draft>.matchDrafts(rows: Map<Long, SavedText.Draft>) = all { (id, draft) ->
    rows[id]?.let { it.to?.key == draft.to?.key && it.version() == draft.version() } == true
}

internal fun List<SavedText>.byDraftId(): Map<Long, SavedText.Draft> = associate { row ->
    require(row is SavedText.Draft)
    val id = requireNotNull(row.id)
    require(id > 0)
    id to row
}.also { require(it.size == size) }

/** A read after each DELETE also serves as the preflight for the next one. Stop on
 * a changed selection, incomplete snapshot or unconfirmed write. Never replay a DELETE. */
internal suspend fun LibraryClient.removeReviewedDrafts(
    selection: DraftSelection, current: () -> Boolean, revision: () -> Long,
    prepare: suspend (SavedText.Draft) -> Boolean,
): DraftRemoval {
    val remaining = selection.entries.toMutableMap()
    var confirmed = 0
    suspend fun snapshot(): Map<Long, SavedText.Draft> {
        // The queue reports invalidations, including our own deletions. Discard a read
        // overtaken by an event, but bound retries if another client keeps writing.
        repeat(2) {
            currentCoroutineContext().ensureActive()
            check(current())
            val before = revision()
            val rows = draftSnapshot().byDraftId()
            currentCoroutineContext().ensureActive()
            check(current())
            if (before == revision()) return rows
        }
        throw ChatFailure(Problem.Server)
    }
    try {
        var rows = snapshot()
        for ((id, draft) in selection.entries) {
            if (!remaining.matchDrafts(rows)) break
            // A local write can suspend. Check the reviewed versions again after it finishes.
            if (prepare(draft) && !remaining.matchDrafts(snapshot())) break
            currentCoroutineContext().ensureActive()
            if (!current()) break
            try {
                delete(CollectionKind.Drafts, id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                // A failed response can still mean the server applied this exact write.
            }
            rows = snapshot()
            if (id in rows) break
            remaining.remove(id)
            confirmed++
        }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
    }
    return DraftRemoval(confirmed, selection.entries.size)
}
