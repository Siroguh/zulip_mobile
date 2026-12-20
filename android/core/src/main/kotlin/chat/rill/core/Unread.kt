package chat.rill.core

/** Changing an interior ID need not change either endpoint or the count. Keep the IDs in
 * the queue and publish an opaque revision for invalidating counter reviews. */
class UnreadRevision

data class UnreadRow(val chat: Conversation, val first: Long, val last: Long, val count: Int, val mentions: Int,
                     val revision: UnreadRevision? = null)

enum class UnreadKind { Any, Topic, Followed, Direct }

/** The server marks newer matches by ID, independently of display order or loaded pages. */
data class UnreadFrom(val visit: Long, val feed: Feed, val id: Long, val conversation: String, val sender: Long, val timestamp: Long)

fun Workspace.canUnreadFrom(level: Int): Boolean {
    if (level < 155 || !mutesLoaded) return false
    return when (screen) {
        is Screen.Thread -> (screen.chat as? Conversation.Thread)?.topic != "" || level >= 334
        is Screen.Timeline -> true
        is Screen.Results -> !screen.inbox && screen.query.canMarkRange && screen.query.terms.isNotEmpty() && screen.query.issue(level) == null
        else -> false
    }
}

fun Workspace.unreadFrom(id: Long, level: Int): UnreadFrom? {
    if (!canUnreadFrom(level) || inspection != null || moving != null) return null
    val message = transcriptMessages().find { it.id == id } ?: return null
    val chat = message.conversation
    if (message.sender.id in mutedUsers || chat.mutedDirect(mutedUsers) || chat.key in topicMoves ||
        screen is Screen.Thread && screen.chat.key != chat.key) return null
    return UnreadFrom(visit, feed ?: return null, id, chat.key, message.sender.id, message.timestamp)
}

/** A listed topic keeps its own indicator even if muted and absent from home totals. */
fun Workspace.topicUnread(chat: Conversation.Thread): UnreadRow? =
    if (subscriptions[chat.channel.id]?.channel == chat.channel) unreads?.byConversation?.get(chat.key) else null

class Inbox(val rows: List<UnreadRow>, val incomplete: Boolean) {
    val conversations = rows.associateBy { it.chat.key }
    val channels = buildMap<Long, Int> {
        for (row in rows) {
            val id = (row.chat as? Conversation.Thread)?.channel?.id ?: continue
            put(id, getOrDefault(id, 0) + row.count)
        }
    }
    val total = rows.sumOf { it.count }
    val mentions = rows.sumOf { it.mentions }

    fun next(state: Workspace, kind: UnreadKind): UnreadRow? {
        val current = (state.screen as? Screen.Thread)?.chat?.key
        return rows.asSequence().filter { it.chat.key != current && when (kind) {
            UnreadKind.Any -> true
            UnreadKind.Topic -> it.chat is Conversation.Thread
            UnreadKind.Followed -> state.policies[it.chat.key] == TopicVisibility.Followed
            UnreadKind.Direct -> it.chat is Conversation.Direct
        } }.minByOrNull { it.first }
    }
}

/** Apply current mutes and subscriptions without throwing away unread state for hidden topics. */
fun Workspace.inbox(me: Person, includeMutedTopics: Boolean = false): Inbox? {
    val snapshot = unreads ?: return null
    val rows = snapshot.rows.mapNotNull { row ->
        val chat = row.chat
        if (chat.mutedDirect(mutedUsers) || !includeMutedTopics && chat.visibility(policies, subscriptions) == TopicVisibility.Muted)
            return@mapNotNull null
        when (chat) {
            is Conversation.Thread -> {
                val channel = subscriptions[chat.channel.id]?.channel ?: return@mapNotNull null
                row.copy(chat = chat.copy(channel = channel))
            }
            is Conversation.Direct -> row.copy(chat = Conversation.Direct.of(chat.people.map { inboxPeople[it.id] ?: it }, me))
        }
    }
    return Inbox(rows, snapshot.incomplete)
}
