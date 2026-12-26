package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Bind review to the open topic and the current authorization, independent of new arrivals. */
data class SummaryTarget internal constructor(val thread: Conversation.Thread, val visit: Long,
                                              internal val permissionVersion: Long, internal val grant: GroupPermission)

fun Workspace.summaryTarget(preferences: PreferenceState): SummaryTarget? {
    val thread = (screen as? Screen.Thread)?.chat as? Conversation.Thread ?: return null
    val grant = topicRules.summarize ?: return null
    if (!preferences.available(Preference.HideAI) || preferences.enabled(Preference.HideAI) != false ||
        preferences.saving == Preference.HideAI || thread.key in topicMoves || problem != null ||
        topicRules.canonical(thread.topic) != thread.topic || messages.none { it.id > 0 && it.conversation.key == thread.key }) return null
    return SummaryTarget(thread, visit, permissionVersion, grant)
}

fun Workspace.hasUnread(target: SummaryTarget) = unreads?.byConversation?.containsKey(target.thread.key) == true ||
    messages.any { it.unread && it.conversation.key == target.thread.key }

/** Menu eligibility can reuse membership from this live queue. Check again on explicit generation. */
class TopicSummaries internal constructor(private val client: ChatClient, private val cache: WorkspaceCache,
                                          private val current: () -> SummaryTarget?) {
    private suspend fun allowed(target: SummaryTarget, fresh: Boolean): Boolean {
        val queue = cache.queue ?: return false
        if (target != current()) return false
        val permission = target.grant
        val id = client.me.id
        if (id in permission.users) return true
        if (permission.groups.isEmpty()) return false
        val revision = cache.directoryVersion
        val cached = if (fresh) null else cache.membership ?: cache.groups
        val directory = cached ?: GroupDirectory(client.permissionGroups().associateBy { it.id }, emptyList())
        currentCoroutineContext().ensureActive()
        if (cache.queue !== queue || cache.directoryVersion != revision || target != current()) return false
        if (cached == null) cache.membership = directory
        return directory.allows(permission, id)
    }

    suspend fun available(target: SummaryTarget) = allowed(target, fresh = false)

    suspend fun generate(target: SummaryTarget): MessageBody {
        val queue = cache.queue
        if (!allowed(target, fresh = true)) throw ChatFailure(Problem.Forbidden)
        val result = client.summarize(target.thread)
        currentCoroutineContext().ensureActive()
        if (cache.queue !== queue || target != current()) throw ChatFailure(Problem.Forbidden)
        return result
    }
}
