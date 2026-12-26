package chat.zurill.core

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
    private val words = query.suggestionWords().filter(String::isNotEmpty)

    internal fun matches(label: String) = words.all { label.contains(it, ignoreCase = true) }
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

/** Index a single unread snapshot. Typing only tests labels and visibility, and folding
 * a heading never changes the matching rows or their order. */
class InboxSummaries(state: Workspace, rows: List<UnreadRow>, preferences: PreferenceState, empty: String,
                     channels: List<Channel> = state.channels) {
    private class Entry(val row: UnreadRow, val label: String, val visibility: TopicVisibility = TopicVisibility.Default)
    private class Group(val channel: Channel, val topics: List<Entry>)
    private val direct: List<Entry>
    private val groups: List<Group>

    init {
        val people = mutableListOf<Entry>()
        val grouped = mutableMapOf<Long, MutableList<Entry>>()
        for (row in rows) when (val chat = row.chat) {
            is Conversation.Direct -> {
                val label = chat.people.filterNot { it.id in state.mutedUsers }.joinToString(" ") { it.name }
                if (label.isNotEmpty()) people.add(Entry(row, label))
            }
            is Conversation.Thread -> {
                val label = "#${chat.channel.name} ${chat.topic.ifEmpty { empty }}"
                grouped.getOrPut(chat.channel.id) { mutableListOf() }
                    .add(Entry(row, label, chat.visibility(state.policies, state.subscriptions)))
            }
        }
        people.sortByDescending { it.row.last }
        direct = people
        groups = channels.mapNotNull { channel ->
            val topics = grouped[channel.id] ?: return@mapNotNull null
            val resolvedLast = state.topicOrder(channel, preferences) == Setting.TopicOrder.ResolvedLast
            topics.sortWith(compareBy<Entry> { it.visibility == TopicVisibility.Muted }
                .thenBy { resolvedLast && (it.row.chat as Conversation.Thread).resolved }.thenByDescending { it.row.last })
            Group(channel, topics)
        }
    }

    fun sections(filter: InboxFilter): InboxSections {
        val messages = direct.mapNotNull { if (filter.matches(it.label)) it.row else null }
        val sections = groups.mapNotNull { group ->
            val topics = group.topics.mapNotNull { entry ->
                if (filter.topics.includes(entry.visibility) && filter.matches(entry.label)) entry.row else null
            }
            if (topics.isEmpty()) null else InboxChannel(group.channel, topics)
        }
        return InboxSections(messages, sections)
    }
}
