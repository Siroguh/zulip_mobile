package chat.rill.core

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

/** A retry belongs to exactly one unchanged composition. Topic keys are case-insensitive,
 * but Zulip requires identical request parameters when reusing an idempotency key. */
data class SendAttempt(val id: UUID, val topic: String?, val started: Long = System.currentTimeMillis(), val uncertain: Boolean = false) {
    fun duplicateRisk(level: Int, now: Long = System.currentTimeMillis()) = uncertain &&
        (level < 529 || started <= 0 || now < started || now - started >= 86_400_000L)
}

data class LocalDraft(val chat: Conversation, val text: String, val retry: SendAttempt? = null, val problem: Problem? = null,
                      val sending: Boolean = false, val parked: UUID? = null) {
    val key get() = parked?.let { "parked:$it" } ?: chat.key
    override fun toString() = "LocalDraft(redacted)"
}

internal class LocalDrafts(scope: CoroutineScope, storage: DraftStorage?) {
    val writer = DraftWriter(scope, storage?.save)
    private val items = storage?.initial.orEmpty().asReversed().associateByTo(linkedMapOf()) { it.key }
    private val pending = mutableSetOf<String>()
    private val mutable = MutableStateFlow(items.values.reversed())
    val state = mutable.asStateFlow()

    operator fun get(key: String?) = items[key]
    fun sending(key: String?) = key in pending

    private fun publish() {
        val snapshot = items.values.reversed()
        mutable.value = snapshot
        writer.submit(snapshot)
    }

    fun edit(chat: Conversation, text: String) {
        if (items[chat.key]?.text == text) return
        val previous = items.remove(chat.key)
        // Editing cannot cancel an in-flight POST. Keep the original until its outcome is known,
        // including across process death, separately from whatever the user types next.
        if (previous?.sending == true) park(previous, requireNotNull(previous.retry).id)
        if (text.isNotEmpty()) items[chat.key] = LocalDraft(chat, text)
        publish()
    }

    private fun park(draft: LocalDraft, id: UUID) {
        val saved = draft.copy(parked = id)
        items[saved.key] = saved
    }

    fun activate(draft: LocalDraft): Boolean {
        if (items[draft.key] != draft || draft.sending || sending(draft.chat.key)) return false
        if (draft.parked == null) return true
        items.remove(draft.key)
        items.remove(draft.chat.key)?.let { park(it, UUID.randomUUID()) }
        items[draft.chat.key] = draft.copy(parked = null)
        publish()
        return true
    }

    fun discard(draft: LocalDraft): Boolean {
        if (items[draft.key] != draft || draft.sending) return false
        items.remove(draft.key)
        publish()
        return true
    }

    fun dismiss(key: String) {
        items[key]?.let { items[key] = it.copy(problem = null) }
        publish()
    }

    fun move(from: String, to: Conversation) {
        val source = items.remove(from) ?: return
        items[to.key] = LocalDraft(to, listOfNotNull(items.remove(to.key)?.text, source.text).joinToString("\n\n"))
        publish()
    }

    fun begin(chat: Conversation): SendAttempt {
        val draft = items.getValue(chat.key)
        check(pending.add(chat.key))
        val topic = (chat as? Conversation.Thread)?.topic
        val attempt = draft.retry?.takeIf { it.topic == topic } ?: SendAttempt(UUID.randomUUID(), topic)
        items[chat.key] = draft.copy(chat = chat, retry = attempt, problem = null, sending = true)
        publish()
        return attempt
    }

    fun finish(key: String, attempt: SendAttempt, failure: Problem?) {
        pending.remove(key)
        val draft = items[key]?.takeIf { it.retry == attempt } ?: items["parked:${attempt.id}"] ?: return
        if (failure == null) {
            items.remove(draft.key)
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
