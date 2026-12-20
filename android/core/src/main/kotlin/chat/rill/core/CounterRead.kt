package chat.rill.core

/** A counter can refer to a single conversation or to every topic in a channel. Bind the
 * review to the original queue rows, including unshown topics and the first/last IDs. */
data class CounterRead(val target: Feed, val visit: Long, val rows: List<UnreadRow>, val incomplete: Boolean)

fun Workspace.counterRead(target: Feed, level: Int): CounterRead? {
    val snapshot = unreads ?: return null
    if (level < 155 || !mutesLoaded || markingRange || changing != null) return null
    val inbox = screen.navigationView == BuiltInView.Inbox
    val rows = when (target) {
        is Feed.ChannelHistory -> {
            val channel = target.channel
            if (!inbox && screen != Screen.Home(Tab.Channels) || subscriptions[channel.id]?.channel != channel) return null
            snapshot.rows.filter { (it.chat as? Conversation.Thread)?.channel?.id == channel.id }
        }
        is Feed.Chat -> {
            val chat = target.conversation
            val row = snapshot.byConversation[chat.key] ?: return null
            if (chat.mutedDirect(mutedUsers) || chat.key in topicMoves) return null
            if (chat is Conversation.Thread && (subscriptions[chat.channel.id]?.channel != chat.channel ||
                    chat.topic.isEmpty() && level < 334)) return null
            if (screen is Screen.Topics) {
                if (chat !is Conversation.Thread || chat.channel != screen.channel || topics.none { it.name == chat.topic }) return null
            } else if (!inbox) {
                if (screen != Screen.Home(Tab.Recent) && !(screen == Screen.Home(Tab.Direct) && chat is Conversation.Direct)) return null
                if (messages.none { it.conversation.key == chat.key }) return null
            }
            listOf(row)
        }
        else -> return null
    }
    if (rows.isEmpty()) return null
    return CounterRead(target, visit, rows, snapshot.incomplete)
}
