package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class DraftDestinationNotice { Saving, Saved, Changed, Blocked, Unconfirmed }

// Snapshots omit directory labels. The conversation key includes all recipient IDs;
// the version also preserves the exact spelling of a channel topic.
internal fun SavedText.Draft.matchesDraft(other: SavedText.Draft?) =
    other != null && to?.key == other.to?.key && version() == other.version()

/** Editing a destination replaces the complete server record. Never derive the body, ID or
 * destination from an open composer, even if it is linked to this same server draft. */
internal suspend fun LibraryClient.changeDraftDestination(
    original: SavedText.Draft, destination: Conversation, picker: MessageQuotes, current: () -> Boolean,
): DraftDestinationNotice {
    val id = requireNotNull(original.id)
    require(id > 0)
    val allowed = try {
        picker.validateDraftDestination(destination)
    } catch (e: ChatFailure) {
        if (e.problem == Problem.QuoteUnavailable || e.problem == Problem.Forbidden) return DraftDestinationNotice.Blocked
        throw e
    }
    val fresh = draftSnapshot().singleOrNull { it.id == id }
    currentCoroutineContext().ensureActive()
    if (!original.matchesDraft(fresh) || !current()) return DraftDestinationNotice.Changed
    if (!allowed()) return DraftDestinationNotice.Blocked
    val update = original.copy(to = destination, timestamp = System.currentTimeMillis() / 1000)
    val receipt = try {
        save(update)
    } catch (_: Exception) {
        // A lost response can still mean the PATCH succeeded. Read back once, never replay it.
        currentCoroutineContext().ensureActive()
        null
    }
    currentCoroutineContext().ensureActive()
    val saved = try {
        draftSnapshot().singleOrNull { it.id == id }
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }
    return if ((receipt == null || receipt == id) && update.matchesDraft(saved)) DraftDestinationNotice.Saved
        else DraftDestinationNotice.Unconfirmed
}
