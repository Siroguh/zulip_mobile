package chat.rill.core

/** Changing an interior ID need not change either endpoint or the count. Keep the IDs in
 * the queue and publish an opaque revision for invalidating counter reviews. */
class UnreadRevision

data class UnreadRow(val chat: Conversation, val first: Long, val last: Long, val count: Int, val mentions: Int,
                     val revision: UnreadRevision? = null)

enum class UnreadKind { Any, Topic, Followed, Direct }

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
