package chat.rill.core

enum class ChannelAlert { Desktop, Sound, Push, Email, Wildcard }

data class ChannelOptions(
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val color: String = "",
    val alerts: Map<ChannelAlert, Boolean> = emptyMap(),
    val topicOrder: Setting.TopicOrder? = null,
) {
    val validColor get() = color.matches(Regex("#[0-9a-fA-F]{6}"))
}

data class Subscription(val channel: Channel, val options: ChannelOptions = ChannelOptions(), val topics: TopicPolicy = TopicPolicy.Inherit,
                        val folder: Long? = null)

fun Conversation.visibility(policies: Map<String, TopicVisibility>, subscriptions: Map<Long, Subscription>): TopicVisibility {
    if (this !is Conversation.Thread) return TopicVisibility.Default
    val policy = policies[key] ?: TopicVisibility.Default
    return if (policy == TopicVisibility.Default && subscriptions[channel.id]?.options?.muted == true)
        TopicVisibility.Muted else policy
}
