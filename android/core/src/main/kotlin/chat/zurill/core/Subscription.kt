package chat.zurill.core

enum class ChannelAlert(val preference: Preference) {
    Desktop(Preference.ChannelDesktop), Sound(Preference.ChannelSound), Push(Preference.ChannelPush),
    Email(Preference.ChannelEmail), Wildcard(Preference.ChannelWildcard),
}

val PreferenceState.channelDefaults: Map<ChannelAlert, Boolean> get() = buildMap {
    for (alert in ChannelAlert.entries) if (available(alert.preference)) {
        enabled(alert.preference)?.let { put(alert, it) }
    }
}

data class ChannelOptions(
    val pinned: Boolean = false,
    val muted: Boolean = false,
    val color: String = "",
    val alerts: Map<ChannelAlert, Boolean> = emptyMap(),
    val topicOrder: Setting.TopicOrder? = null,
) {
    val validColor get() = color.matches(Regex("#[0-9a-fA-F]{6}"))

    fun differences(defaults: Map<ChannelAlert, Boolean>) = defaults.keys.filter { it in alerts && alerts[it] != defaults[it] }

    // The properties endpoint accepts booleans, not null. Leave inherited values inherited.
    fun resetNotifications(original: ChannelOptions, defaults: Map<ChannelAlert, Boolean>) = copy(
        muted = false, alerts = original.alerts.mapValues { (key, value) -> defaults[key] ?: value },
    )
}

data class Subscription(val channel: Channel, val options: ChannelOptions = ChannelOptions(), val topics: TopicPolicy = TopicPolicy.Inherit,
                        val folder: Long? = null, val posting: PostingRules = PostingRules(), val codeTag: String = "",
                        val recentlyActive: Boolean? = null)

fun Conversation.visibility(policies: Map<String, TopicVisibility>, subscriptions: Map<Long, Subscription>): TopicVisibility {
    if (this !is Conversation.Thread) return TopicVisibility.Default
    return (policies[key] ?: TopicVisibility.Default).effective(subscriptions[channel.id]?.options?.muted == true)
}

internal fun TopicVisibility.effective(channelMuted: Boolean) =
    if (this == TopicVisibility.Default && channelMuted) TopicVisibility.Muted else this
