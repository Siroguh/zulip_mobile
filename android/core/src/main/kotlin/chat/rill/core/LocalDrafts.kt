package chat.rill.core

import java.util.UUID

/** A retry belongs to exactly one unchanged composition. Topic keys are case-insensitive,
 * but Zulip requires identical request parameters when reusing an idempotency key. */
data class SendAttempt(val id: UUID, val topic: String?)

data class LocalDraft(val text: String, val retry: SendAttempt? = null, val problem: Problem? = null) {
    override fun toString() = "LocalDraft(redacted)"
}

internal class LocalDrafts {
    private val items = mutableMapOf<String, LocalDraft>()
    private val pending = mutableSetOf<String>()

    operator fun get(key: String?) = items[key] ?: LocalDraft("")
    fun sending(key: String?) = key in pending

    fun edit(key: String, text: String) {
        if (text.isEmpty()) items.remove(key)
        else if (items[key]?.text != text) items[key] = LocalDraft(text)
    }

    fun dismiss(key: String) {
        items[key]?.let { items[key] = it.copy(problem = null) }
    }

    fun move(from: String, to: String) {
        val source = items.remove(from) ?: return
        items[to] = LocalDraft(listOfNotNull(items[to]?.text, source.text).joinToString("\n\n"))
    }

    fun begin(chat: Conversation): SendAttempt {
        val draft = items.getValue(chat.key)
        check(pending.add(chat.key))
        val topic = (chat as? Conversation.Thread)?.topic
        val attempt = draft.retry?.takeIf { it.topic == topic } ?: SendAttempt(UUID.randomUUID(), topic)
        items[chat.key] = draft.copy(retry = attempt, problem = null)
        return attempt
    }

    fun finish(key: String, attempt: SendAttempt, failure: Problem?) {
        pending.remove(key)
        val draft = items[key]?.takeIf { it.retry == attempt } ?: return // Already composing another message.
        if (failure == null) {
            items.remove(key)
            return
        }
        val problem = when (failure) {
            Problem.Rejected, Problem.MissingChannel, Problem.BroadcastDenied, Problem.Forbidden,
            Problem.Credentials, Problem.RateLimit, Problem.SendPending -> failure
            else -> Problem.Send
        }
        val keep = problem == Problem.Send || problem == Problem.SendPending || problem == Problem.Credentials || problem == Problem.RateLimit
        items[key] = draft.copy(retry = attempt.takeIf { keep }, problem = problem)
    }
}
