package chat.rill.core

enum class RecentTopics { Standard, All, Followed }

/** An explicit null folder ID selects uncategorized channels. Any folder selection excludes DMs. */
data class RecentFolder(val id: Long?)

data class RecentFilter(
    val topics: RecentTopics = RecentTopics.Standard,
    val folder: RecentFolder? = null,
    val includeDirect: Boolean = true,
    val unread: Boolean = false,
    val participated: Boolean = false,
    val query: String = "",
) {
    val active get() = topics != RecentTopics.Standard || folder != null || !includeDirect || unread || participated
    internal val words = query.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
}

data class RecentRow(val latest: Message, val unread: Boolean, val count: UnreadRow?, val visibility: TopicVisibility)

/** Only conversation summaries can use an unconfirmed message as their last line. */
fun Workspace.conversationPreviews(): List<Message> {
    if (screen !is Screen.Home || outgoing.isEmpty()) return messages
    // Keep an accepted reply in server order even when another conversation
    // catches up first. Unconfirmed rows stay in composition order at the end.
    val replies = outgoing.sortedBy { it.delivered ?: Long.MAX_VALUE }
    return buildList(messages.size + replies.size) {
        var index = 0
        for (reply in replies) {
            while (index < messages.size && (reply.delivered == null || messages[index].id < reply.delivered)) add(messages[index++])
            add(reply.preview)
        }
        while (index < messages.size) add(messages[index++])
    }
}

/** Participation is based on loaded history. Unread state can extend beyond those pages,
 * including muted topics deliberately exposed by the All topics filter. */
fun Workspace.recentRows(me: Long, emptyTopic: String): List<RecentRow> {
    val filter = recentFilter
    val keyword = filter.query.trim()
    val groups = conversationPreviews().asReversed().groupBy { it.conversation.key }
    val counts = unreads?.byConversation
    return groups.values.mapNotNull { rows ->
        val latest = rows.first()
        val chat = latest.conversation
        val visibility = chat.visibility(policies, subscriptions)
        when (chat) {
            is Conversation.Direct -> if (!filter.includeDirect || filter.folder != null || chat.people.all { it.id in mutedUsers }) return@mapNotNull null
            is Conversation.Thread -> {
                if (filter.topics == RecentTopics.Standard && visibility == TopicVisibility.Muted ||
                    filter.topics == RecentTopics.Followed && visibility != TopicVisibility.Followed) return@mapNotNull null
                if (filter.folder != null) {
                    val subscription = subscriptions[chat.channel.id] ?: return@mapNotNull null
                    if (subscription.folder != filter.folder.id) return@mapNotNull null
                }
            }
        }
        val count = counts?.get(chat.key)?.takeIf { chat !is Conversation.Thread || chat.channel.id in subscriptions }?.copy(chat = chat)
        val unread = count != null || (unreads == null || unreads.incomplete) && rows.any { it.unread && it.sender.id !in mutedUsers }
        if (filter.unread && !unread || filter.participated && rows.none { it.sender.id == me }) return@mapNotNull null
        if (filter.words.isNotEmpty()) {
            val label = when (chat) {
                is Conversation.Thread -> "${chat.channel.name} ${chat.topic.ifEmpty { emptyTopic }}"
                is Conversation.Direct -> chat.people.filterNot { it.id in mutedUsers }.joinToString(" ") { it.name }
            }
            if (!filter.words.all { label.contains(it, true) } && rows.none { it.sender.id !in mutedUsers &&
                    (it.sender.name.contains(keyword, true) || !it.collapsed && it.preview.contains(keyword, true)) }) return@mapNotNull null
        }
        RecentRow(latest, unread, count, visibility)
    }
}
