package chat.rill.core

/** A counter can refer to a single conversation or to every topic in a channel. Bind the
 * review to the original queue rows, including unshown topics and the first/last IDs. */
data class CounterRead(val target: Feed, val visit: Long, val rows: List<UnreadRow>, val incomplete: Boolean)

/** Review the server's whole narrow, not just messages visible at the bottom. in:home
 * excludes muted topics, but server queries still include messages from muted people. */
fun Workspace.endRead(level: Int): CounterRead? {
    val snapshot = unreads ?: return null
    if (level < 155 || !mutesLoaded || newer || loading || pausedForLink || inspection != null || moving != null) return null
    val rows = when (screen) {
        is Screen.Thread -> {
            val chat = screen.chat
            if (chat.key in topicMoves || chat.mutedDirect(mutedUsers)) return null
            if (chat is Conversation.Thread && (subscriptions[chat.channel.id]?.channel != chat.channel ||
                    chat.topic.isEmpty() && level < 334)) return null
            listOf(snapshot.byConversation[chat.key] ?: return null)
        }
        is Screen.Timeline -> {
            val channel = screen.channel
            if (channel != null) {
                if (subscriptions[channel.id]?.channel != channel) return null
                snapshot.rows.filter { (it.chat as? Conversation.Thread)?.channel?.id == channel.id }
            } else snapshot.rows.filter { it.chat.visibility(policies, subscriptions) != TopicVisibility.Muted }
        }
        else -> return null
    }
    if (rows.none { !it.chat.mutedDirect(mutedUsers) }) return null
    return CounterRead(feed ?: return null, visit, rows, snapshot.incomplete)
}

/** Absence of a badge is not evidence that a topic or channel is fully read. Check the
 * complete index, including muted topics, and bind the review to the listed destination. */
data class ListedUnread(val target: Feed, val visit: Long, val latest: Long?)

fun Workspace.listedUnread(target: Feed, level: Int): ListedUnread? {
    val snapshot = unreads ?: return null
    if (level < 155 || !mutesLoaded || snapshot.incomplete || topicBrowser != null) return null
    val latest = when (target) {
        is Feed.ChannelHistory -> {
            val channel = target.channel
            if (screen != Screen.Home(Tab.Channels) || subscriptions[channel.id]?.channel != channel ||
                snapshot.rows.any { (it.chat as? Conversation.Thread)?.channel?.id == channel.id }) return null
            null
        }
        is Feed.Chat -> {
            val thread = target.conversation as? Conversation.Thread ?: return null
            if (subscriptions[thread.channel.id]?.channel != thread.channel || thread.topic.isEmpty() && level < 334 ||
                thread.key in snapshot.byConversation || thread.key in topicMoves) return null
            when (screen) {
                is Screen.Topics -> if (screen.channel == thread.channel) topics.find { it.name == thread.topic }?.lastMessageId else null
                Screen.Home(Tab.Recent) -> messages.lastOrNull { it.conversation.key == thread.key }?.takeIf { it.conversation == thread }?.id
                else -> null
            } ?: return null
        }
        else -> return null
    }
    return ListedUnread(target, visit, latest)
}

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
