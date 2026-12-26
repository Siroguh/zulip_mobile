package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.jsoup.Jsoup

enum class BroadcastAction { Send, Schedule, Edit }
enum class BroadcastStep { Checking, Confirm, Denied, Changed, Failed }

class BroadcastReview internal constructor(
    val chat: Conversation.Thread, val action: BroadcastAction, val step: BroadcastStep,
    val mention: String? = null, val subscribers: Int = 0, val changed: Boolean = false,
)

private const val LARGE_AUDIENCE = 15
internal val wildcard = Regex("""@\*\*(all|everyone|stream|channel|topic)\*\*""")
internal data class Wildcards(val channel: String?, val topic: Boolean)

/** Use Zulip's rendering to tell a real wildcard from a Markdown example, escaped
 * syntax, or silent mention. Older servers only include the '*' user ID. */
internal fun renderedBroadcast(html: String): Wildcards {
    val mentions = Jsoup.parseBodyFragment(html).select("span.user-mention, span.topic-mention").filter {
        !it.hasClass("silent") && it.text().startsWith('@') &&
            it.parents().none { parent -> parent.normalName() in setOf("code", "pre", "blockquote") }
    }
    return Wildcards(mentions.firstOrNull { it.attr("data-user-id") == "*" }?.text(),
        mentions.any { it.hasClass("topic-mention") })
}

/** Like Zulip web, count distinct senders and reactors in available history. The
 * server also checks participants outside the loaded window at submission time. */
private suspend fun ChatClient.largeTopic(chat: Conversation.Thread, state: Workspace): Boolean {
    val participants = mutableSetOf(me.id)
    fun large(messages: List<Message>): Boolean {
        for (message in messages) {
            if (message.conversation.key != chat.key) continue
            participants.add(message.sender.id)
            for (reaction in message.reactions) participants.add(reaction.userId)
            if (participants.size > LARGE_AUDIENCE) return true
        }
        return false
    }
    if (large(state.messages)) return true
    if ((state.screen as? Screen.Thread)?.chat?.key == chat.key && !state.newer && !state.loading) return false
    return large(messages(Feed.Chat(chat)).messages)
}

internal suspend fun ChatClient.mayBroadcast(policy: MessagePolicy): Boolean {
    val actor = MessageCheck(this, policy)
    if (policy.level >= 352) return policy.broadcast?.let { actor.allows(it) } ?: true
    val legacy = policy.legacyBroadcast ?: return true
    if (legacy == 1 || legacy == 6) return legacy == 1
    val role = actor.role()
    val admin = role == UserRole.Administrator || role == UserRole.Owner
    val moderator = admin || role == UserRole.Moderator
    return when (legacy) {
        2 -> moderator || role == UserRole.Member
        3 -> moderator || actor.directory().groups.values.any { it.system && it.name == "role:fullmembers" && me.id in it.members }
        5 -> admin
        7 -> moderator
        else -> false
    }
}

/** Check before creating a send attempt. A cancelled review must never become an
 * uncertain send or leave a pending scheduled write. Keep subscriber IDs private. */
class BroadcastChecks internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                           private val workspace: () -> Workspace) {
    private val mutable = MutableStateFlow<BroadcastReview?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var confirm: (() -> Unit)? = null
    internal val permissionVersion get() = workspace().permissionVersion

    fun close() {
        request?.cancel()
        request = null
        confirm = null
        mutable.value = null
    }

    fun confirm(review: BroadcastReview) {
        if (review === mutable.value && review.step == BroadcastStep.Confirm) confirm?.invoke()
    }

    internal fun review(chat: Conversation, text: String, action: BroadcastAction,
                        current: () -> Boolean, submit: () -> Unit): Boolean {
        if (mutable.value != null) return true
        if (chat !is Conversation.Thread || !wildcard.containsMatchIn(text)) return false
        val version = permissionVersion
        fun valid() = version == permissionVersion && current()
        fun check(reviewed: Set<Long>?, previous: Wildcards? = null) {
            confirm = null
            mutable.value = BroadcastReview(chat, action, BroadcastStep.Checking)
            request = scope.launch {
                try {
                    if (!valid()) {
                        mutable.value = BroadcastReview(chat, action, BroadcastStep.Changed)
                        return@launch
                    }
                    val mentions = previous ?: renderedBroadcast(client.render(text.messageBody()))
                    ensureActive()
                    val ids = if (mentions.channel == null) emptySet() else client.subscriberIds(chat.channel.id)
                    ensureActive()
                    val large = ids.size > LARGE_AUDIENCE
                    val restricted = large || mentions.topic && client.largeTopic(chat, workspace())
                    ensureActive()
                    val allowed = !restricted || client.mayBroadcast(workspace().messageRules)
                    ensureActive()
                    when {
                        !valid() -> mutable.value = BroadcastReview(chat, action, BroadcastStep.Changed)
                        !allowed -> mutable.value = BroadcastReview(chat, action, BroadcastStep.Denied,
                            if (large) mentions.channel else "@topic", ids.size)
                        (large || reviewed != null) && ids != reviewed -> {
                            confirm = { check(ids, mentions) }
                            mutable.value = BroadcastReview(chat, action, BroadcastStep.Confirm, mentions.channel, ids.size, reviewed != null)
                        }
                        else -> {
                            mutable.value = null
                            submit()
                        }
                    }
                } catch (_: Exception) {
                    ensureActive()
                    mutable.value = BroadcastReview(chat, action, BroadcastStep.Failed)
                }
            }
        }
        check(null)
        return true
    }
}
