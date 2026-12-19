package chat.rill.core

import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.*

/** A retry belongs to exactly one unchanged composition. Topic keys are case-insensitive,
 * but Zulip requires identical request parameters when reusing an idempotency key. */
data class SendAttempt(val id: UUID, val topic: String?)

data class LocalDraft(val chat: Conversation, val text: String, val retry: SendAttempt? = null, val problem: Problem? = null,
                      val sending: Boolean = false) {
    override fun toString() = "LocalDraft(redacted)"
}

internal class LocalDrafts(scope: CoroutineScope, storage: DraftStorage?) {
    val writer = DraftWriter(scope, storage?.save)
    private val items = storage?.initial.orEmpty().asReversed().associateByTo(linkedMapOf()) { it.chat.key }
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
        items.remove(chat.key)
        if (text.isNotEmpty()) items[chat.key] = LocalDraft(chat, text)
        publish()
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
        val draft = items[key]?.takeIf { it.retry == attempt } ?: return // Already composing another message.
        if (failure == null) {
            items.remove(key)
            publish()
            return
        }
        val problem = when (failure) {
            Problem.Rejected, Problem.MissingChannel, Problem.BroadcastDenied, Problem.Forbidden,
            Problem.Credentials, Problem.RateLimit, Problem.SendPending -> failure
            else -> Problem.Send
        }
        val keep = problem == Problem.Send || problem == Problem.SendPending || problem == Problem.Credentials || problem == Problem.RateLimit
        items[key] = draft.copy(retry = attempt.takeIf { keep }, problem = problem, sending = false)
        publish()
    }
}
