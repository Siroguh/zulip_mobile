package chat.rill.core

enum class MoveRange { One, FromHere, EntireTopic }

enum class TopicVisibility { Default, Muted, Unmuted, Followed }

fun topicKey(channelId: Long, name: String) = "channel:$channelId:${name.lowercase()}"

/** Display names are never conversation keys, narrow operands or wire topics. */
data class TopicRules(
    val emptyLabel: String? = null,
    val allowEmpty: Boolean? = null,
    val limit: Int = 60,
    val noTopicAlias: Boolean = false,
) {
    fun canonical(input: String): String {
        val name = input.trim()
        return if (name == emptyLabel || noTopicAlias && name == "(no topic)") "" else name
    }

    fun issue(input: String, policy: TopicPolicy): TopicIssue? {
        val name = canonical(input)
        return when {
            name.isEmpty() && (policy == TopicPolicy.RequireName || policy == TopicPolicy.Inherit && allowEmpty == false) -> TopicIssue.Required
            name.isNotEmpty() && policy == TopicPolicy.GeneralOnly -> TopicIssue.GeneralOnly
            name.codePointCount(0, name.length) > limit -> TopicIssue.TooLong
            else -> null
        }
    }
}

enum class TopicIssue { Required, GeneralOnly, TooLong }

fun Workspace.topicPolicy(channel: Channel) = subscriptions[channel.id]?.topics ?: TopicPolicy.Inherit

fun Workspace.topicIssue(chat: Conversation?): TopicIssue? {
    if (chat !is Conversation.Thread) return null
    // An unsubscribed public channel can override the organization default.
    val policy = subscriptions[chat.channel.id]?.topics ?: TopicPolicy.AllowEmpty
    return topicRules.issue(chat.topic, policy)
}

fun Workspace.destination(move: Move): Conversation.Thread? {
    val to = move.to.copy(topic = topicRules.canonical(move.to.topic))
    if (move.from.channel.id == to.channel.id && move.from.topic == to.topic) return null
    return to.takeIf { topicIssue(it) == null }
}

data class Move(
    val messageId: Long,
    val from: Conversation.Thread,
    val to: Conversation.Thread,
    val range: MoveRange,
    val notifyOld: Boolean = false,
    val notifyNew: Boolean = true,
)

interface TopicClient {
    suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility)
    suspend fun move(move: Move)
    suspend fun deleteTopic(thread: Conversation.Thread)
}

data class MoveEditor(val move: Move, val channels: List<Channel> = emptyList())

private val String.resolvedTopic get() = startsWith("✔ ")
val Topic.resolved get() = name.resolvedTopic
val Conversation.Thread.resolved get() = topic.resolvedTopic
fun Conversation.Thread.toggleResolved() = copy(topic = if (resolved) topic.removePrefix("✔ ") else "✔ $topic")

fun Workspace.topicOrder(channel: Channel, preferences: PreferenceState): Setting.TopicOrder {
    val default = preferences.topicOrder ?: return Setting.TopicOrder.Recent
    return subscriptions[channel.id]?.options?.topicOrder ?: default
}

/** Use the same activity ranking in the list and when selecting the first eligible (unread) topic. */
fun List<Topic>.orderedBy(order: Setting.TopicOrder) = sortedWith(
    compareBy<Topic> { order == Setting.TopicOrder.ResolvedLast && it.resolved }.thenByDescending { it.lastMessageId }
)
