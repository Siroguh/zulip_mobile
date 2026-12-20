package chat.rill.core

/** Local display choices never change the account's unread totals or the global next-unread target. */
data class InboxFilter(
    val topics: RecentTopics = RecentTopics.Standard,
    val query: String = "",
    val foldedChannels: Set<Long> = emptySet(),
    val foldedFolders: Set<Long> = emptySet(),
) {
    val filtered get() = topics != RecentTopics.Standard || query.isNotBlank()
    val folded get() = foldedChannels.isNotEmpty() || foldedFolders.isNotEmpty()
    val canMarkAll get() = !filtered && !folded
    private val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)

    fun matches(chat: Conversation, visibility: TopicVisibility, muted: Set<Long>, empty: String): Boolean {
        val label = when (chat) {
            is Conversation.Direct -> chat.people.filterNot { it.id in muted }.joinToString(" ") { it.name }.ifEmpty { return false }
            is Conversation.Thread -> {
                if (topics == RecentTopics.Standard && visibility == TopicVisibility.Muted ||
                    topics == RecentTopics.Followed && visibility != TopicVisibility.Followed) return false
                "#${chat.channel.name} ${chat.topic.ifEmpty { empty }}"
            }
        }
        return words.all { label.contains(it, ignoreCase = true) }
    }
}

/** Without a registration index keep paging the REST narrow. These are page counts, never account totals. */
fun Workspace.inboxPage(): List<UnreadRow> {
    if ((screen as? Screen.Results)?.inbox != true || unreads != null) return emptyList()
    return browsableMessages().filter { it.unread && it.sender.id !in mutedUsers }.groupBy { it.conversation.key }.values.map { group ->
        UnreadRow(group.last().conversation, group.first().id, group.last().id, group.size, group.count { it.mentioned })
    }
}

/** Group only the visible subset. Channel and topic ordering mirror their respective lists. */
data class InboxChannel(val channel: Channel, val topics: List<UnreadRow>)
data class InboxSections(val direct: List<UnreadRow>, val channels: List<InboxChannel>) {
    val empty get() = direct.isEmpty() && channels.isEmpty()
}

fun Workspace.inboxSections(rows: List<UnreadRow>, preferences: PreferenceState, empty: String): InboxSections {
    val visible = rows.filter { inboxFilter.matches(it.chat, it.chat.visibility(policies, subscriptions), mutedUsers, empty) }
    val grouped = visible.groupBy { (it.chat as? Conversation.Thread)?.channel?.id }
    val sections = channels.mapNotNull { channel ->
        val topics = grouped[channel.id] ?: return@mapNotNull null
        val resolvedLast = topicOrder(channel, preferences) == Setting.TopicOrder.ResolvedLast
        InboxChannel(channel, topics.sortedWith(compareBy<UnreadRow> { it.chat.visibility(policies, subscriptions) == TopicVisibility.Muted }
            .thenBy { resolvedLast && (it.chat as Conversation.Thread).resolved }.thenByDescending { it.last }))
    }
    return InboxSections(grouped[null].orEmpty().sortedByDescending { it.last }, sections)
}
