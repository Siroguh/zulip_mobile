package chat.rill.core

data class ChannelCounter(val count: Int, val dot: Boolean)

/** A muted channel can have unmuted exceptions. Show those first; only fall back to muted
 * messages in a muted channel. This fallback never contributes to the home total. */
fun Workspace.channelCounters(inbox: Inbox?, policy: Setting.ChannelCounts?): Map<Long, ChannelCounter> {
    if (inbox == null) return emptyMap()
    val counters = inbox.channels.mapValuesTo(mutableMapOf()) { ChannelCounter(it.value, policy == Setting.ChannelCounts.None) }
    if (policy == null) return counters
    val muted = mutableMapOf<Long, Int>()
    for (row in unreads?.rows.orEmpty()) {
        val id = (row.chat as? Conversation.Thread)?.channel?.id ?: continue
        if (id !in counters && subscriptions[id]?.options?.muted == true) muted[id] = (muted[id] ?: 0) + row.count
    }
    for ((id, count) in muted) counters[id] = ChannelCounter(count, policy != Setting.ChannelCounts.All)
    return counters
}

val Screen.navigationView get() = when (this) {
    is Screen.Home -> BuiltInView.Recent.takeIf { tab == Tab.Recent }
    is Screen.Results -> BuiltInView.Inbox.takeIf { inbox }
    is Screen.Timeline -> BuiltInView.Feed.takeIf { channel == null }
    else -> null
}

/** The current home view always shows its own count. Other views respect the summary setting. */
data class ViewCounters(val home: BuiltInView?, val active: BuiltInView?, val summary: Boolean?, val inbox: Inbox?) {
    fun count(view: BuiltInView?): Int? = when {
        view == BuiltInView.Mentions -> inbox?.mentions
        view == null -> null
        summary == null || home == null -> inbox?.total.takeIf { view == BuiltInView.Inbox }
        view == home && (summary || active == home) -> inbox?.total
        else -> null
    }?.takeIf { it > 0 }
}
