package chat.zurill.core

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Encrypted with the composition. A timestamp alone cannot distinguish edits within a second. */
data class DraftVersion(val id: Long?, val text: String, val timestamp: Long, val topic: String?) {
    override fun toString() = "DraftVersion(redacted)"
}

data class DraftLink(val token: UUID = UUID.randomUUID(), val base: DraftVersion? = null, val pending: DraftVersion? = null) {
    internal val id get() = base?.id ?: pending?.id
}

internal fun SavedText.Draft.version() = DraftVersion(id, text, timestamp, (to as? Conversation.Thread)?.topic)

// Zulip normalizes leading newlines and trailing whitespace. Keep the exact local source.
private fun SavedText.Draft.matches(version: DraftVersion?) = version != null &&
    (version.id == null || version.id == id) && version.timestamp == timestamp &&
    version.topic == (to as? Conversation.Thread)?.topic && (text == version.text || text == version.text.messageBody())

enum class DraftSyncIssue { Conflict, Unconfirmed, Unavailable }

/** One serial writer per visible account. Debounce edits, but never cancel a POST just because
 * another keystroke arrived. The journal survives a lost response, pause, or process death. */
internal class ComposerDraftSync(
    private val client: LibraryClient, private val drafts: LocalDrafts, private val preferences: StateFlow<PreferenceState>,
    private val library: Library, private val allowed: (Conversation) -> Boolean, private val changed: (LocalDraft) -> Unit,
) {
    // A settings batch may disable and re-enable synchronization on the same live queue.
    // Give that reset its own identity so even a conflated update cancels the old request.
    private class Connection(val queue: Any)
    private val connection = MutableStateFlow<Connection?>(null)
    private val revision = MutableStateFlow(0L)
    private val issues = MutableStateFlow<Map<UUID, DraftSyncIssue>>(emptyMap())
    val problems = issues.asStateFlow()
    private val destinations = MutableStateFlow<Set<String>>(emptySet())
    val available = destinations.asStateFlow()
    private val consumed = mutableMapOf<UUID, LocalDraft>()
    private var inFlight: SavedText.Draft? = null

    init {
        drafts.consumed = { draft ->
            val link = draft.sync
            if (link != null && (link.base != null || link.pending != null)) consumed[link.token] = draft
        }
    }

    fun reset() {
        connection.value = connection.value?.let { Connection(it.queue) }
        consumed.clear()
        issues.value = emptyMap()
        destinations.value = emptySet()
        drafts.detachAll()
    }

    fun connect(queue: Any?) {
        if (queue === connection.value?.queue) return
        destinations.value = emptySet()
        connection.value = queue?.let(::Connection)
    }
    fun refresh() { revision.value++ }

    suspend fun prepareRemoval(entry: SavedText.Draft): Boolean {
        val active = inFlight
        check(active == null || active.id != entry.id && (active.id != null || active.to?.key != entry.to?.key))
        val persisted = drafts.keepMatchingReplyLocal(entry)
        consumed.values.removeAll { it.sync?.id == entry.id }
        return persisted
    }

    private fun selected(draft: LocalDraft) = library.state.value?.draftSelection?.includes(drafts.link(draft)?.id, draft.chat) == true

    private fun ready(queue: Connection) = connection.value === queue && preferences.value.syncComposer &&
        library.state.value?.editing !is SavedText.Draft

    @OptIn(FlowPreview::class)
    suspend fun watch() {
        combine(connection, preferences, library.state) { queue, settings, panel ->
            queue?.takeIf { settings.syncComposer && panel?.editing !is SavedText.Draft }
        }.distinctUntilChanged().collectLatest { queue ->
            if (queue == null) return@collectLatest
            val selection = library.state.map { it?.draftSelection }.distinctUntilChanged()
            combine(drafts.state, revision, drafts.writer.failure, selection) { rows, event, _, _ -> rows to event }
                .debounce(1_000).collect { (rows, event) ->
                    if (ready(queue) && revision.value == event) reconcile(queue, event, rows)
                }
        }
    }

    private fun eligible(draft: LocalDraft) = draft.sync != null && draft.parked == null && !drafts.sending(draft.key) &&
        draft.retry == null && draft.problem == null && draft.redirect == null && draft.text.messageLength() in 1..preferences.value.messageLimit &&
        '\u0000' !in draft.text && (draft.chat as? Conversation.Thread)?.topic?.contains('\u0000') != true && allowed(draft.chat)

    private suspend fun reconcile(queue: Connection, event: Long, rows: List<LocalDraft>) {
        val active = rows.filter(::eligible)
        val tokens = active.mapTo(mutableSetOf()) { requireNotNull(it.sync).token }
        issues.value = issues.value.filterKeys { it in tokens }
        if (drafts.writer.failure.value) return
        val snapshot = try {
            client.draftSnapshot().also { list ->
                require(list.all { it.id != null && it.id > 0 } && list.distinctBy { it.id }.size == list.size)
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            issues.value = tokens.associateWith { DraftSyncIssue.Unavailable }
            return
        }
        currentCoroutineContext().ensureActive()
        if (!ready(queue) || revision.value != event || drafts.writer.failure.value) return
        // A server draft without a local link might be an independent manual copy. Offer it
        // for review, never silently insert it into an empty reply or combine two drafts.
        val byConversation = snapshot.groupBy { it.to?.key }
        destinations.value = byConversation.keys.filterNotNull().toSet()

        // Only a matching, unchanged server copy may be removed after clear, schedule or
        // confirmed delivery. A local-only discard or move never requests deletion.
        for ((token, draft) in consumed.toMap()) {
            if (selected(draft)) continue
            val link = requireNotNull(draft.sync)
            val remote = snapshot.singleOrNull { it.id == link.id && it.to?.key == draft.chat.key }
            consumed.remove(token)
            if (remote != null && (remote.matches(link.base) || remote.matches(link.pending)) &&
                drafts.state.value.none { drafts.link(it)?.id == remote.id }) {
                try {
                    inFlight = remote
                    client.delete(CollectionKind.Drafts, requireNotNull(remote.id))
                } catch (_: Exception) {
                    currentCoroutineContext().ensureActive()
                } finally {
                    inFlight = null
                    invalidate()
                }
                return // Recheck the next mutation against a fresh snapshot.
            }
        }

        val parked = rows.filter { it.parked != null }.mapNotNullTo(mutableSetOf()) { drafts.link(it)?.id }
        for (draft in active) {
            if (drafts[draft.key] !== draft || !eligible(draft) || selected(draft)) continue
            val link = requireNotNull(drafts.link(draft))
            val sameChat = byConversation[draft.chat.key].orEmpty()
            val pending = link.pending
            val base = link.base
            val remote = sameChat.singleOrNull { it.id == base?.id }
            val matched = pending?.let { attempt -> sameChat.singleOrNull { it.matches(attempt) } }?.takeUnless { row ->
                rows.any { it !== draft && drafts.link(it)?.id == row.id }
            }
            when {
                matched != null && pending != null -> {
                    drafts.updateLink(link, link.copy(base = pending.copy(id = matched.id), pending = null))
                    report(link, null)
                    if (draft.text != pending.text) refresh()
                }
                pending != null -> report(link, DraftSyncIssue.Unconfirmed)
                base == null && sameChat.any { it.id !in parked || it.text.messageBody() == draft.text.messageBody() } ->
                    report(link, DraftSyncIssue.Conflict)
                base != null && (remote == null || remote.timestamp < base.timestamp || remote.version().topic != base.topic ||
                    (draft.chat as? Conversation.Thread)?.topic != base.topic) -> report(link, DraftSyncIssue.Conflict)
                remote != null && base != null && !remote.matches(base) -> {
                    // A clean mirror can advance. Never merge divergent text, move the
                    // destination or discard a local copy because the server removed it.
                    if (remote.text.isBlank() || draft.text != base.text && draft.text != remote.text) {
                        report(link, DraftSyncIssue.Conflict)
                    } else {
                        drafts.updateLink(link, link.copy(base = remote.version()), remote.text)?.let(changed)
                        report(link, null)
                    }
                }
                draft.text == base?.text -> report(link, null)
                else -> {
                    val entry = SavedText.Draft(link.base?.id, draft.text, draft.chat, System.currentTimeMillis() / 1000)
                    try {
                        inFlight = entry
                        save(queue, event, draft, link, entry)
                    } finally {
                        inFlight = null
                    }
                    return
                }
            }
        }
    }

    private suspend fun save(queue: Connection, event: Long, draft: LocalDraft, link: DraftLink, entry: SavedText.Draft) {
        val writing = link.copy(pending = entry.version())
        val marked = drafts.updateLink(link, writing) ?: return
        try {
            drafts.writer.flush()
            currentCoroutineContext().ensureActive()
        } catch (e: CancellationException) {
            // The request has not left this process yet.
            drafts.updateLink(writing, link)
            throw e
        }
        if (!ready(queue) || event != revision.value || drafts[draft.key] !== marked || !eligible(marked) || selected(marked) || drafts.writer.failure.value) {
            drafts.updateLink(writing, link)
            return
        }
        try {
            val id = client.save(entry)
            currentCoroutineContext().ensureActive()
            require(id > 0 && (entry.id == null || entry.id == id))
            // Confirm the exact contents on the following read before treating this as a
            // clean mirror. A concurrent edit can land between the preflight and response.
            val saved = link.copy(pending = entry.version().copy(id = id))
            drafts.updateLink(writing, saved)
            consumed[link.token]?.let { consumed[link.token] = it.copy(sync = saved) }
            report(link, null)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            report(link, DraftSyncIssue.Unconfirmed)
        } finally {
            invalidate()
        }
    }

    private fun report(link: DraftLink, issue: DraftSyncIssue?) {
        issues.value = if (issue == null) issues.value - link.token else issues.value + (link.token to issue)
    }

    private fun invalidate() {
        library.apply(setOf(Change.Saved(CollectionKind.Drafts)))
        refresh()
    }
}
