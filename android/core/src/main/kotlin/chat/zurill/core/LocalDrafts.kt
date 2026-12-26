package chat.zurill.core

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

/** A retry belongs to exactly one unchanged composition. Topic keys are case-insensitive,
 * but Zulip requires identical request parameters when reusing an idempotency key. */
data class SendAttempt(val id: UUID, val topic: String?, val started: Long = System.currentTimeMillis(), val uncertain: Boolean = false,
                       val queue: String? = null) {
    override fun toString() = "SendAttempt(redacted)"
    fun duplicateRisk(level: Int, now: Long = System.currentTimeMillis()) = uncertain &&
        (level < 529 || started <= 0 || now < started || now - started >= 86_400_000L)
}

data class LocalDraft(val chat: Conversation, val text: String, val retry: SendAttempt? = null, val problem: Problem? = null,
                      val sending: Boolean = false, val parked: UUID? = null, val redirect: TopicMove? = null,
                      val unconfirmedSchedule: Long? = null, val offline: Boolean = false, val sync: DraftLink? = null) {
    init { require(!offline || parked != null && !sending && retry == null && unconfirmedSchedule == null) }
    val key get() = parked?.let { "parked:$it" } ?: chat.key
    val movable get() = !sending && retry?.uncertain != true && unconfirmedSchedule == null
    override fun toString() = "LocalDraft(redacted)"
}

internal class LocalDrafts(scope: CoroutineScope, storage: DraftStorage?) {
    var consumed: (LocalDraft) -> Unit = {}
    val writer = DraftWriter(scope, storage?.save)
    // Keep sync bookkeeping out of the editor's identity. Confirmations, move reviews and
    // paste undo compare LocalDraft references and should survive a background save.
    private val links = mutableMapOf<UUID, DraftLink>()
    private fun LocalDraft.forEditor(): LocalDraft {
        val link = sync ?: return this
        links[link.token] = link
        return copy(sync = DraftLink(link.token))
    }
    fun link(draft: LocalDraft): DraftLink? = draft.sync?.let { links[it.token] ?: it }
    private fun LocalDraft.forStorage() = if (sync == null) this else copy(sync = link(this))
    private val items = storage?.initial.orEmpty().asReversed().map { it.forEditor() }.associateByTo(linkedMapOf()) { it.key }
    var routes = items.values.mapNotNull { it.redirect }.associateBy { it.from }
        set(value) {
            if (value == field) return
            field = value
            // Store move warnings alongside encrypted drafts so a restart can't bypass review.
            items.replaceAll { _, draft ->
                val redirect = value[draft.chat.key]
                if (draft.redirect == redirect) draft else draft.copy(redirect = redirect)
            }
            publish()
        }
    private val mutable = MutableStateFlow(items.values.reversed())
    val state = mutable.asStateFlow()

    operator fun get(key: String?) = items[key]
    fun sending(key: String?) = key != null && items.values.any { it.sending && it.chat.key == key }

    private fun publish() {
        val snapshot = items.values.reversed()
        if (snapshot == mutable.value) return
        mutable.value = snapshot
        links.keys.retainAll(snapshot.mapNotNullTo(mutableSetOf()) { it.sync?.token })
        writer.submit(snapshot.map { it.forStorage() })
    }

    fun edit(chat: Conversation, text: String, synchronize: Boolean = false) {
        if (items[chat.key]?.let { !it.sending && it.text == text } == true) return
        val previous = items.remove(chat.key)
        // Editing cannot cancel an in-flight POST. Keep the original until its outcome is known,
        // including across process death, separately from whatever the user types next.
        if (previous?.sending == true) park(previous, requireNotNull(previous.retry).id)
        val active = previous?.takeUnless { it.sending }
        if (text.isNotEmpty()) {
            val link = if (synchronize) active?.sync ?: DraftLink() else null
            items[chat.key] = LocalDraft(chat, text, redirect = routes[chat.key], sync = link)
        } else if (active != null) consumed(active.forStorage())
        publish()
    }

    fun detachAll() {
        items.replaceAll { _, draft -> if (draft.sync == null) draft else draft.copy(sync = null) }
        publish()
    }

    /** A matching reply waiting for its first POST may have been held back solely by
     * this server copy. Keep it local until the next edit instead of recreating the copy. */
    suspend fun keepMatchingReplyLocal(entry: SavedText.Draft): Boolean {
        val draft = items[entry.to?.key] ?: return false
        val link = link(draft) ?: return false
        if (draft.sending || draft.retry != null || link.base != null || link.pending != null ||
            draft.text.messageBody() != entry.text.messageBody()) return false
        items[draft.key] = draft.copy(sync = null)
        publish()
        writer.flush()
        if (writer.failure.value) throw ChatFailure(Problem.Storage)
        return true
    }

    /** A reply can be parked or edited again while its save is in flight. Attach the ID to
     * that exact composition, never to a replacement which happens to have the same audience. */
    fun updateLink(before: DraftLink, after: DraftLink, remoteText: String? = null): LocalDraft? {
        val draft = items.values.singleOrNull { link(it) == before } ?: return null
        links[before.token] = after
        if (remoteText == null || remoteText == draft.text) {
            writer.submit(mutable.value.map { it.forStorage() })
            return draft
        }
        val next = draft.copy(text = remoteText)
        items[draft.key] = next
        publish()
        return next
    }

    fun openServer(chat: Conversation, entry: SavedText.Draft): Boolean {
        if (entry.id == null || entry.text.isBlank() || sending(chat.key)) return false
        val active = items[chat.key]
        if (active?.movable == false) return false
        // Opening a conflicting copy is an explicit choice. Preserve the previous reply,
        // including its delivery status, without leaving two writers for the same ID.
        val existing = items.values.singleOrNull { link(it)?.id == entry.id }
        if (existing != null && existing.parked != null && existing.chat.key == chat.key && existing.text == entry.text &&
            existing.retry == null && existing.problem == null) items.remove(existing.key)
        items.replaceAll { _, draft ->
            if (draft === existing) draft.copy(sync = null) else draft
        }
        items.remove(chat.key)?.let {
            if (it.text != entry.text || it.retry != null || it.problem != null) park(it, UUID.randomUUID())
        }
        items[chat.key] = LocalDraft(chat, entry.text, redirect = routes[chat.key], sync = DraftLink(base = entry.version())).forEditor()
        publish()
        return true
    }

    private fun park(draft: LocalDraft, id: UUID) {
        val saved = draft.copy(parked = id)
        items[saved.key] = saved
    }

    /** A reply made from saved history is always separate from the live composer. */
    fun editOffline(chat: Conversation, text: String) {
        val previous = items.values.firstOrNull { it.offline && it.chat.key == chat.key }
        if (previous?.text == text) return
        if (previous != null) items.remove(previous.key)
        if (text.isNotEmpty()) {
            val draft = LocalDraft(chat, text, parked = previous?.parked ?: UUID.randomUUID(),
                redirect = routes[chat.key], offline = true)
            items[draft.key] = draft
        }
        publish()
    }

    /** A cancellation may reach Zulip even when Android never gets the response. Persist a
     * separate, visibly unconfirmed copy before issuing DELETE; never displace a reply yet. */
    fun backupScheduled(id: Long, chat: Conversation, text: String): LocalDraft {
        val copy = LocalDraft(chat, text, parked = UUID.randomUUID(), redirect = routes[chat.key], unconfirmedSchedule = id)
        items[copy.key] = copy
        publish()
        return copy
    }

    fun confirmCancellation(key: String): LocalDraft? {
        val copy = items[key]?.takeIf { it.unconfirmedSchedule != null }?.copy(unconfirmedSchedule = null) ?: return null
        items[key] = copy
        publish()
        return copy
    }

    fun activate(draft: LocalDraft, reviewed: Boolean = false): Boolean {
        if (items[draft.key] != draft || draft.sending || sending(draft.chat.key)) return false
        if (draft.unconfirmedSchedule != null && !reviewed) return false
        if (draft.parked == null) return true
        items.remove(draft.key)
        items.remove(draft.chat.key)?.let { park(it, UUID.randomUUID()) }
        items[draft.chat.key] = draft.copy(parked = null, unconfirmedSchedule = null, offline = false)
        publish()
        return true
    }

    fun putAside(draft: LocalDraft): Boolean {
        if (draft.parked != null || items[draft.key] !== draft || !draft.movable || sending(draft.key)) return false
        items.remove(draft.key)
        park(draft, UUID.randomUUID())
        publish()
        return true
    }

    fun discard(draft: LocalDraft) = discard(listOf(draft))

    /** A stale selection must never delete the remaining subset or a replacement draft. */
    fun discard(selection: List<LocalDraft>): Boolean {
        if (selection.isEmpty() || selection.any { items[it.key] !== it || it.sending }) return false
        selection.forEach { items.remove(it.key) }
        publish()
        return true
    }

    fun dismiss(key: String) {
        val draft = items[key]?.takeIf { it.problem != null } ?: return
        items[key] = draft.copy(problem = null)
        publish()
    }

    /** Never combine text from two conversations, or transplant an uncertain delivery. */
    fun move(source: LocalDraft, to: Conversation) {
        if (!source.movable || items[source.key]?.copy(redirect = source.redirect) != source || sending(source.key) || sending(to.key)) return
        items.remove(source.key)
        items.remove(to.key)?.let { park(it, UUID.randomUUID()) }
        items[to.key] = LocalDraft(to, source.text, redirect = routes[to.key])
        publish()
    }

    fun begin(chat: Conversation, queue: String?): SendAttempt {
        val draft = items.getValue(chat.key)
        check(!draft.sending)
        val topic = (chat as? Conversation.Thread)?.topic
        val attempt = draft.retry?.takeIf { it.topic == topic } ?: SendAttempt(UUID.randomUUID(), topic, queue = queue)
        items[chat.key] = draft.copy(chat = chat, retry = attempt, problem = null, sending = true)
        publish()
        return attempt
    }

    fun finish(key: String, attempt: SendAttempt, failure: Problem?) {
        val draft = items.values.singleOrNull { it.chat.key == key && it.retry?.id == attempt.id } ?: return
        if (failure == null) {
            items.remove(draft.key)
            consumed(draft.forStorage())
            publish()
            return
        }
        val problem = when (failure) {
            Problem.Rejected, Problem.MissingChannel, Problem.BroadcastDenied, Problem.Forbidden,
            Problem.Credentials, Problem.RateLimit, Problem.SendPending -> failure
            else -> Problem.Send
        }
        val keep = problem == Problem.Send || problem == Problem.SendPending || problem == Problem.Credentials || problem == Problem.RateLimit
        val retry = attempt.takeIf { keep }?.copy(uncertain = attempt.uncertain || problem == Problem.Send || problem == Problem.SendPending)
        items[draft.key] = draft.copy(retry = retry, problem = problem, sending = false)
        publish()
    }
}
