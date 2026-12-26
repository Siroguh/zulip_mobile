package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

// Bound the snapshot to 1 MiB of IDs. Never delete a prefix of an oversized history.
private const val maxDirectDeletionIds = 1024 * 1024 / Long.SIZE_BYTES

/** Freeze the exact IDs before the first write. The reviewed row can be anywhere in the DM. */
internal suspend fun ChatClient.clearDirect(
    chat: Conversation.Direct, anchor: Long, policy: MessagePolicy, valid: () -> Boolean,
    removing: (Long) -> Unit, removed: (Long) -> Unit,
) {
    val context = currentCoroutineContext()
    fun requireCurrent() {
        context.ensureActive()
        if (!valid()) throw ChatFailure(Problem.Forbidden)
    }
    // Only an explicit rate-limit rejection is safe to repeat. A retry of a write
    // must recheck the message and grants after waiting, even on a live queue.
    suspend fun <T> request(block: suspend (retry: Boolean) -> T): T {
        var retries = 0
        while (true) {
            requireCurrent()
            try {
                return block(retries > 0)
            } catch (failure: ChatFailure) {
                val wait = failure.retryInMillis ?: 60_000L
                if (failure.problem != Problem.RateLimit || retries >= 3 || wait !in 0L..120_000L) throw failure
                requireCurrent()
                delay(wait.coerceAtLeast(1_000L))
                retries++
            }
        }
    }
    suspend fun MessageCheck.requireAdmin() {
        val role = role()
        requireCurrent()
        if (role != UserRole.Administrator && role != UserRole.Owner) throw ChatFailure(Problem.Forbidden)
    }
    val participants = chat.people.mapTo(mutableSetOf()) { it.id } + me.id
    if (anchor <= 0 || participants.any { it <= 0 } || policy.level < 155) throw ChatFailure(Problem.Forbidden)
    val check = MessageCheck(this, policy)
    request { check.requireAdmin() }

    val pages = mutableListOf<LongArray>()
    val grants = mutableMapOf<Long, DeleteAccess>()
    var count = 0
    var before: Long? = null
    var found = false
    var oldestOwn: Long? = null
    while (true) {
        val position = before?.let { Position.Before(it) } ?: Position.Latest
        val page = request { directDeletionPage(chat, position, historyPageSize) }
        requireCurrent()
        val rows = page.messages
        if (page.historyLimited || before == null && !page.newest ||
            before != null && page.anchor != null && page.anchor != before || rows.size > historyPageSize ||
            rows.isEmpty() && !page.oldest || count + rows.size > maxDirectDeletionIds) throw ChatFailure(Problem.Server)
        val ids = LongArray(rows.size)
        for ((i, row) in rows.asReversed().withIndex()) {
            if (row.id <= 0 || row.timestamp < 0 || before != null && row.id >= before || row.conversation.key != chat.key ||
                row.sender.id !in participants) throw ChatFailure(Problem.Server)
            // A DM grant and bot ownership are shared per sender; deadlines still apply to every row.
            val access = grants.getOrPut(row.sender.id) { request { deleteAccess(row, policy, check) }.also { requireCurrent() } }
            if (!policy.deletable(row, access)) throw ChatFailure(Problem.Forbidden)
            if (access == DeleteAccess.Own) oldestOwn = minOf(oldestOwn ?: row.timestamp, row.timestamp)
            if (row.id == anchor) found = true
            ids[i] = row.id
            before = row.id
        }
        pages.add(ids)
        count += rows.size
        if (page.oldest) break
    }
    if (!found || request { messageConversation(anchor) }.key != chat.key) throw ChatFailure(Problem.Forbidden)
    // A long history scan can outlive the role cached at the start of preflight.
    request { MessageCheck(this, policy).requireAdmin() }
    val timed = oldestOwn
    for (ids in pages) for (id in ids) {
        request { retry ->
            if (retry) {
                val fresh = MessageCheck(this, policy)
                fresh.requireAdmin()
                val page = directDeletionPage(chat, Position.Around(id), 1)
                requireCurrent()
                val row = page.messages.singleOrNull()
                if (page.historyLimited || page.anchor != null && page.anchor != id || row == null || row.id != id || row.conversation.key != chat.key ||
                    row.sender.id !in grants || deleteAccess(row, policy, fresh) != grants[row.sender.id])
                    throw ChatFailure(Problem.Forbidden)
                requireCurrent()
            }
            if (timed != null && policy.deleteLimit != null && policy.now() - timed >= policy.deleteLimit)
                throw ChatFailure(Problem.Forbidden)
            removing(id)
            requireCurrent()
            change(id, MessageChange.Delete)
        }
        removed(id)
    }
}
