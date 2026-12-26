package chat.zurill.core

/** A new revision invalidates reviews even when just an interior ID changes. Only copy
 * the IDs of a changed conversation; never retain its messages or the mutable queue. */
class UnreadRevision private constructor(private val ids: LongArray, private val mentions: Set<Long>) {
    constructor(ids: Collection<Long> = emptyList(), mentions: Set<Long> = emptySet()) :
        this(ids.toLongArray().apply { sort() }, mentions.toSet())

    fun row(chat: Conversation) = UnreadRow(chat, ids.first(), ids.last(), ids.size, mentions.size, this)

    internal operator fun contains(id: Long) = ids.binarySearch(id) >= 0
    internal fun collectInto(target: MutableSet<Long>) { ids.forEach { target.add(it) } }
    internal fun collectMatching(read: Set<Long>, into: MutableSet<Long>) {
        if (ids.size < read.size) ids.filterTo(into) { it in read }
        else read.filterTo(into) { it in this }
    }

    internal fun adjust(row: UnreadRow, read: Set<Long>, add: UnreadMark?): UnreadRow? {
        if (ids.size != row.count) return row
        val insert = add?.takeIf { it.id !in this }
        val removed = if (ids.size < read.size) ids.count { it != add?.id && it in read }
            else read.count { it != add?.id && it in this }
        if (removed == 0 && insert == null) return row
        val next = LongArray(ids.size - removed + if (insert == null) 0 else 1)
        if (next.isEmpty()) return null
        var index = 0
        for (id in ids) if (id == add?.id || id !in read) next[index++] = id
        if (insert != null) {
            next[index] = insert.id
            next.sort()
        }
        val marked = mentions.filterTo(mutableSetOf()) { it == add?.id || it !in read }
        if (insert?.mentioned == true) marked.add(insert.id)
        return UnreadRevision(next, marked).row(row.chat)
    }
}

data class UnreadRow(val chat: Conversation, val first: Long, val last: Long, val count: Int, val mentions: Int,
                     val revision: UnreadRevision? = null)

enum class UnreadKind { Any, Topic, Followed, Direct }

/** Preserve an earlier boundary even when only the latest page is visible on entry. */
fun Workspace.unreadStart(): Long? {
    if (screen is Screen.Timeline && screen.direct) return transcriptMessages().firstOrNull {
        it.unread && it.sender.id !in mutedUsers
    }?.id
    val chat = (screen as? Screen.Thread)?.chat ?: return null
    if (chat.mutedDirect(mutedUsers)) return null
    val first = unreads?.takeUnless { it.incomplete }?.byConversation?.get(chat.key)?.first
    if (first != null && first < (messages.firstOrNull()?.id ?: return null) && more) return first
    return messages.firstOrNull { it.unread && it.sender.id !in mutedUsers }?.id
}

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

/** A viewport can contain stale keys after a mute or a page change. Recheck only those
 * rows, keeping the server request in history order regardless of scroll direction. */
internal fun Workspace.visibleReads(visible: List<Long>, pending: Set<Long>): List<Long> =
    visible.distinct().filter { it != changing && it !in pending && transcriptMessage(it)?.unread == true }.sorted()

fun Workspace.unreadFrom(id: Long, level: Int): UnreadFrom? {
    if (!canUnreadFrom(level) || inspection != null || moving != null) return null
    val message = transcriptMessage(id) ?: return null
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
