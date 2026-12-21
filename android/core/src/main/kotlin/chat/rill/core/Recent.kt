package chat.rill.core

import kotlinx.coroutines.*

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
    internal val words = query.suggestionWords().filter { it.isNotEmpty() }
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

/** Group one visible snapshot once. Typing and filter changes reuse the summaries and
 * only inspect message previews when the conversation label doesn't match. */
class ConversationSummaries(state: Workspace, me: Long, emptyTopic: String, directInbox: Inbox? = null) {
    private class Entry(val row: RecentRow, val messages: List<Message>, val label: String,
                        val folder: RecentFolder?, val participated: Boolean)

    private val muted = state.mutedUsers
    private val direct = state.screen == Screen.Home(Tab.Direct)
    private val entries = state.conversationPreviews().asReversed().groupBy { it.conversation.key }.values.mapNotNull { rows ->
        val latest = rows.first()
        val chat = latest.conversation
        if (direct && (chat !is Conversation.Direct || chat.mutedDirect(muted))) return@mapNotNull null
        val visibility = chat.visibility(state.policies, state.subscriptions)
        val label = when (chat) {
            is Conversation.Thread -> "${chat.channel.name} ${chat.topic.ifEmpty { emptyTopic }}"
            is Conversation.Direct -> {
                if (direct) "" else chat.people.filterNot { it.id in muted }.joinToString(" ") { it.name }
                    .ifEmpty { return@mapNotNull null }
            }
        }
        val folder = (chat as? Conversation.Thread)?.let { state.subscriptions[it.channel.id] }?.let { RecentFolder(it.folder) }
        val count = if (direct) directInbox?.conversations?.get(chat.key)
            else state.unreads?.byConversation?.get(chat.key)?.takeIf { chat !is Conversation.Thread || folder != null }?.copy(chat = chat)
        val fallback = if (direct) directInbox == null else state.unreads == null || state.unreads.incomplete
        val unread = count != null || fallback && rows.any { it.unread && it.sender.id !in muted }
        Entry(RecentRow(latest, unread, count, visibility), rows, label, folder, rows.any { it.sender.id == me })
    }

    private fun Entry.included(filter: RecentFilter): Boolean {
        if (filter.folder != null && filter.folder != folder || filter.unread && !row.unread ||
            filter.participated && !participated) return false
        if (row.latest.conversation is Conversation.Direct) return filter.includeDirect
        return when (filter.topics) {
            RecentTopics.Standard -> row.visibility != TopicVisibility.Muted
            RecentTopics.Followed -> row.visibility == TopicVisibility.Followed
            RecentTopics.All -> true
        }
    }

    private fun Entry.named(filter: RecentFilter, keyword: String): Boolean {
        val chat = row.latest.conversation
        return if (direct && chat is Conversation.Direct) chat.people.any { it.id !in muted && it.name.contains(keyword, true) }
            else filter.words.all { label.contains(it, true) }
    }

    fun search(filter: RecentFilter): ConversationMatches {
        val keyword = filter.query.trim()
        val pending = mutableListOf<PendingPreview>()
        val matches = mutableListOf<RecentRow>()
        for (entry in entries) {
            if (!entry.included(filter)) continue
            if (keyword.isEmpty() || entry.named(filter, keyword)) {
                matches.add(entry.row)
                continue
            }
            val cold = mutableListOf<Message>()
            val hit = entry.messages.any { message ->
                if (message.sender.id in muted) return@any false
                if (message.sender.name.contains(keyword, true)) return@any true
                if (message.collapsed) return@any false
                val text = message.cachedPreview
                if (text == null) cold.add(message)
                text?.contains(keyword, true) == true
            }
            if (hit) matches.add(entry.row)
            else if (cold.isNotEmpty()) pending.add(PendingPreview(matches.size, entry.row, cold))
        }
        return ConversationMatches(matches, keyword, pending)
    }
}

internal class PendingPreview(val before: Int, val row: RecentRow, val messages: List<Message>)

/** A cold preview can add a result, never displace a known match. Merge in activity order. */
class ConversationMatches internal constructor(val rows: List<RecentRow>, private val keyword: String,
                                               private val pending: List<PendingPreview>) {
    val searching get() = pending.isNotEmpty()

    suspend fun complete(): List<RecentRow> {
        if (!searching) return rows
        return withContext(Dispatchers.Default) {
            buildList {
                var index = 0
                for (candidate in pending) {
                    while (index < candidate.before) add(rows[index++])
                    if (candidate.messages.any { ensureActive(); it.preview.contains(keyword, true) }) add(candidate.row)
                }
                while (index < rows.size) add(rows[index++])
            }
        }
    }
}
