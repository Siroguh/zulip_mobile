package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class ScheduleNotice { Changed, Blocked, Unconfirmed, Parked }

/** A new directory snapshot creates new DM instances. Compare the complete reviewed audience
 * and labels, including topic case, rather than relying on object identity or just the ID. */
internal fun Delivery.matches(other: Delivery?): Boolean {
    if (other == null || id != other.id || content != other.content || at != other.at || failed != other.failed) return false
    val chat = (target as? DeliveryTarget.Message)?.chat
    val fresh = (other.target as? DeliveryTarget.Message)?.chat
    return if (chat is Conversation.Direct && fresh is Conversation.Direct) chat.people == fresh.people else target == other.target
}

internal class ScheduledDrafts(
    private val client: ChatClient,
    private val drafts: LocalDrafts,
    private val postingIssue: suspend (Conversation) -> PostingIssue?,
    private val allowed: (Conversation) -> Boolean,
    private val open: (LocalDraft) -> Unit,
) {
    suspend fun reclaim(item: Delivery): ScheduleNotice? {
        val chat = (item.target as? DeliveryTarget.Message)?.chat ?: return ScheduleNotice.Blocked
        val id = item.id ?: return ScheduleNotice.Blocked
        if (!allowed(chat) || item.content.isBlank()) return ScheduleNotice.Blocked
        val existing = drafts.state.value.find { it.unconfirmedSchedule == id && it.chat.key == chat.key && it.text == item.content }
        val copy = existing ?: drafts.backupScheduled(id, chat, item.content)
        var attempted = false
        try {
            drafts.writer.flush()
            if (drafts.writer.failure.value) throw ChatFailure(Problem.Storage)
            val fresh = client.pending(ScheduleKind.Messages).singleOrNull { it.id == id }
            currentCoroutineContext().ensureActive()
            if (!item.matches(fresh)) return ScheduleNotice.Changed
            if (postingIssue(chat) != null || !allowed(chat) || drafts[copy.key] != copy) return ScheduleNotice.Blocked
            attempted = true
            try {
                client.unschedule(ScheduleKind.Messages, id)
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                return ScheduleNotice.Unconfirmed
            }
            currentCoroutineContext().ensureActive()
            val draft = drafts.confirmCancellation(copy.key) ?: return ScheduleNotice.Parked
            if (!allowed(chat)) return ScheduleNotice.Parked
            open(draft)
            return null
        } finally {
            if (!attempted && existing == null) drafts[copy.key]?.let(drafts::discard)
        }
    }
}
