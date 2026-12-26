package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A missing setting is unsupported. A null destination disables reports. Only
 * load private channel metadata while an administrator is choosing a destination. */
data class Moderation(val channelId: Long?, val channels: List<Channel>? = null) {
    companion object { const val LEVEL = 331 }

    val current get() = channels?.singleOrNull { it.id == channelId }
    internal fun accepts(next: Channel?) = channels != null && next?.id != channelId &&
        (next == null || next.private && next.id > 0 && channels.singleOrNull { it.id == next.id } == next)
}

data class MessageReport(
    val message: Message,
    val reason: String = "",
    val description: String = "",
    val sending: Boolean = false,
    val submitted: Boolean = false,
    val problem: Problem? = null,
) {
    val length get() = description.codePointCount(0, description.length)
    val valid get() = !sending && !submitted && reason.isNotBlank() && length <= 1000 &&
        (reason != "other" || description.isNotBlank())
}

class Reports(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<MessageReport?>(null)
    val state = mutable.asStateFlow()
    private val reasons = MutableStateFlow(emptyMap<String, String>())
    val options = reasons.asStateFlow()

    internal fun configure(types: Map<String, String>) {
        reasons.value = types
        val report = mutable.value ?: return
        if (report.submitted || report.sending) return
        if (types.isEmpty()) close()
        else if (report.reason !in types) mutable.value = report.copy(reason = "")
    }

    fun open(message: Message) {
        if (reasons.value.isNotEmpty() && mutable.value == null) mutable.value = MessageReport(message)
    }

    fun close() { if (mutable.value?.sending != true) mutable.value = null }

    fun edit(reason: String, description: String) {
        val report = mutable.value?.takeUnless { it.sending || it.submitted } ?: return
        if (reason.isEmpty() || reason in reasons.value) {
            mutable.value = report.copy(reason = reason, description = description, problem = null)
        }
    }

    fun submit() {
        val report = mutable.value?.takeIf { it.valid && it.reason in reasons.value } ?: return
        mutable.value = report.copy(sending = true, problem = null)
        scope.launch {
            try {
                client.report(report.message.id, report.reason, report.description.trim())
                ensureActive()
                mutable.value = MessageReport(report.message, submitted = true)
            } catch (e: ChatFailure) {
                mutable.value = report.copy(problem = e.problem)
                configure(reasons.value)
            }
        }
    }
}
