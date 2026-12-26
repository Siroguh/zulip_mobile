package chat.zurill.core

import kotlinx.coroutines.*

enum class RecentTopics {
    Standard, All, Followed;

    internal fun includes(visibility: TopicVisibility) = when (this) {
        Standard -> visibility != TopicVisibility.Muted
        Followed -> visibility == TopicVisibility.Followed
        All -> true
    }
}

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

data class RecentRow(val latest: Message, val unread: Boolean, val count: UnreadRow?, val visibility: TopicVisibility,
                     val match: LocalMatch? = null, val participants: List<Person> = emptyList())

/** Use only the sender or the same spoiler-safe preview used by the list. */
class LocalMatch private constructor(val message: Message, internal val keyword: String, val sender: Boolean,
                                     val excerpt: String, val range: IntRange, private val from: Int, private val to: Int) {
    val runs by lazy {
        if (sender || message.widget != null) listOf(Run(excerpt)) else buildList {
            if (from != 0) add(Run("…"))
            var offset = 0
            for (run in message.body.previewRuns) {
                val end = offset + run.text.length
                if (end > from && offset < to) {
                    // A math or emoji run is one visual object even when the match is inside its source.
                    add(if (run.math != null || run.unicode != null || offset >= from && end <= to) run
                        else run.copy(text = run.text.substring(maxOf(0, from - offset), minOf(run.text.length, to - offset))))
                }
                offset = end
                if (offset >= to) break
            }
            if (to < message.preview.length) add(Run("…"))
        }
    }

    companion object {
        internal fun find(message: Message, keyword: String, preview: String?): LocalMatch? {
            val name = message.sender.name
            val nameStart = name.indexOf(keyword, ignoreCase = true)
            val sender = nameStart >= 0
            val text = if (sender) name else preview ?: return null
            val start = if (sender) nameStart else text.indexOf(keyword, ignoreCase = true)
            if (start < 0) return null
            // Keep the hit near the start even for a long code block. Don't split surrogate pairs.
            var from = if (start <= 32) 0 else start - 18
            if (from > 0) {
                val space = (from until start).firstOrNull { text[it].isWhitespace() }
                if (space != null) from = space + 1
            }
            var to = (start + keyword.length + 96).coerceAtMost(text.length)
            if (from > 0 && text[from].isLowSurrogate()) from--
            if (to < text.length && text[to].isLowSurrogate()) to++
            val prefix = if (from > 0) "…" else ""
            val excerpt = prefix + text.substring(from, to) + if (to < text.length) "…" else ""
            val offset = prefix.length + start - from
            return LocalMatch(message, keyword, sender, excerpt, offset until offset + keyword.length, from, to)
        }
    }
}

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
        val participants = if (direct) emptyList() else rows.asSequence().map { it.sender }
            .filterNot { it.id in muted }.distinctBy { it.id }.toList()
        Entry(RecentRow(latest, unread, count, visibility, participants = participants), rows, label, folder, rows.any { it.sender.id == me })
    }

    private fun Entry.included(filter: RecentFilter): Boolean {
        if (filter.folder != null && filter.folder != folder || filter.unread && !row.unread ||
            filter.participated && !participated) return false
        if (row.latest.conversation is Conversation.Direct) return filter.includeDirect
        return filter.topics.includes(row.visibility)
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
            val hit = entry.messages.firstNotNullOfOrNull { message ->
                if (message.sender.id in muted) return@firstNotNullOfOrNull null
                val text = if (message.collapsed) null else message.cachedPreview
                val hit = LocalMatch.find(message, keyword, text)
                if (hit == null && text == null && !message.collapsed) cold.add(message)
                hit
            }
            if (cold.isNotEmpty()) pending.add(PendingPreview(matches.size, entry.row, cold, hit != null))
            if (hit != null) matches.add(entry.row.copy(match = hit))
        }
        return ConversationMatches(matches, keyword, pending)
    }
}

internal class PendingPreview(val before: Int, val row: RecentRow, val messages: List<Message>, val hasEarlierHit: Boolean)

/** Merge in activity order, upgrading an existing excerpt when a newer reply matches. */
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
                    val hit = candidate.messages.firstNotNullOfOrNull {
                        ensureActive()
                        LocalMatch.find(it, keyword, it.preview)
                    }
                    if (hit != null) {
                        add(candidate.row.copy(match = hit))
                        if (candidate.hasEarlierHit) index++
                    }
                }
                while (index < rows.size) add(rows[index++])
            }
        }
    }
}
