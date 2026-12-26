package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class MoveGroups(val within: GroupPermission? = null, val across: GroupPermission? = null, val resolve: GroupPermission? = null)

data class MovePolicy(
    val groups: MoveGroups = MoveGroups(),
    val legacyWithin: Int? = null, val legacyAcross: Int? = null,
    val withinLimit: Long? = null, val acrossLimit: Long? = null,
)

enum class MoveIssue { Topic, Channel, Resolve, Post, Create, Expired }

/** A message menu and the M shortcut review the same visible anchor, never the surrounding feed. */
class MessageMove internal constructor(val id: Long, val thread: Conversation.Thread, private val sender: Long,
                                       private val timestamp: Long, private val visit: Long, private val version: Long,
                                       private val access: MoveAccess) {
    fun movable(now: Long) = access.movable(timestamp, now)

    internal fun available(state: Workspace) = version == state.permissionVersion && movable(state.messageRules.now()) && visible(state)

    internal fun visible(state: Workspace): Boolean {
        if (state.visit != visit || !state.mutesLoaded || sender in state.mutedUsers || thread.key in state.topicMoves) return false
        when (val screen = state.screen) {
            is Screen.Thread -> if (screen.chat.key != thread.key) return false
            is Screen.Results -> if (screen.inbox) return false
            is Screen.Timeline -> Unit
            else -> return false
        }
        val message = state.transcriptMessage(id) ?: return false
        return message.timestamp == timestamp && message.sender.id == sender && message.conversation == thread
    }
}

/** Limits are durations in seconds; null means that no deadline applies to this actor. */
data class MoveAccess(
    val within: Boolean, val across: Boolean, val resolve: Boolean,
    val post: Boolean, val create: Boolean, val admin: Boolean,
    val withinLimit: Long?, val acrossLimit: Long?,
) {
    fun movable(timestamp: Long, now: Long) = (within && (withinLimit == null || now - timestamp < withinLimit)) ||
        (across && (acrossLimit == null || now - timestamp < acrossLimit))

    fun recentSince(move: Move, now: Long): Long? {
        val within = withinLimit?.takeIf { move.from.topic != move.to.topic && !move.resolution }
        val across = acrossLimit?.takeIf { move.from.channel.id != move.to.channel.id }
        return listOfNotNull(within, across).minOrNull()?.let { now - it + 1 }
    }

    fun issue(move: Move, timestamp: Long, now: Long): MoveIssue? {
        val crossing = move.from.channel.id != move.to.channel.id
        val rename = move.from.topic != move.to.topic
        val resolution = move.resolution
        return when {
            crossing && !across -> MoveIssue.Channel
            crossing && !post -> MoveIssue.Post
            resolution && !resolve -> MoveIssue.Resolve
            rename && !resolution && !within -> MoveIssue.Topic
            crossing && !(resolution && move.range == MoveRange.EntireTopic) && acrossLimit != null && now - timestamp >= acrossLimit -> MoveIssue.Expired
            rename && !resolution && withinLimit != null && now - timestamp >= withinLimit -> MoveIssue.Expired
            else -> null
        }
    }
}

internal val Move.resolution get() = from.topic.isNotEmpty() && from.toggleResolved().topic == to.topic

/** A single menu or confirmation shares one membership snapshot, never a cached authorization. */
internal class MessageCheck(private val client: ChatClient, private val policy: MessagePolicy) {
    private var directory: GroupDirectory? = null
    private var role: UserRole? = null
    private var channel: ChannelInfo? = null
    suspend fun role() = role ?: client.currentRole().also {
        currentCoroutineContext().ensureActive()
        role = it
    }
    suspend fun channel(id: Long) = channel?.takeIf { it.channel.id == id } ?: client.channelInfo(id).also { channel = it }
    suspend fun directory() = directory ?: GroupDirectory(client.groups().associateBy { it.id }, emptyList()).also {
        currentCoroutineContext().ensureActive()
        directory = it
    }
    suspend fun allows(group: GroupPermission?) = group != null && (client.me.id in group.users ||
        group.groups.isNotEmpty() && directory().allows(group, client.me.id))

    suspend fun access(source: ChannelInfo, target: ChannelInfo = source): MoveAccess {
        val level = policy.level
        val rules = policy.move
        val role = role()
        val admin = role == UserRole.Owner || role == UserRole.Administrator
        val moderator = admin || role == UserRole.Moderator
        suspend fun legacy(value: Int?) = when (value) {
            1 -> moderator || role == UserRole.Member
            2 -> admin
            3 -> moderator || directory().groups.values.any { it.system && it.name == "role:fullmembers" && client.me.id in it.members }
            4 -> moderator
            5 -> true
            7 -> role == UserRole.Owner
            else -> false
        }
        val enabled = level >= 159 || policy.editing
        val localAdmin = level >= 396 && (admin || role != UserRole.Guest && allows(source.permissions.administer))
        val crossing = target.channel.id != source.channel.id
        val within = enabled && (if (level < 316) legacy(rules.legacyWithin) else allows(rules.groups.within) || localAdmin ||
            level >= 396 && (allows(source.move.within) || crossing && (role != UserRole.Guest && allows(target.permissions.administer) || allows(target.move.within))))
        val across = enabled && (if (level < 310) legacy(rules.legacyAcross) else allows(rules.groups.across) || localAdmin ||
            level >= 396 && allows(source.move.across))
        // Channel administration does not grant resolution. Before 367 it followed the topic-edit setting.
        val resolve = if (level < 367) within else allows(rules.groups.resolve) || level >= 402 &&
            (allows(source.move.resolve) || crossing && allows(target.move.resolve))
        val post = when {
            !crossing -> true
            level >= 333 -> allows(target.post)
            else -> target.legacyPost == 1 || legacy(target.legacyPost)
        }
        return MoveAccess(within, across, resolve, post,
            level < 441 || allows(target.createTopic), admin,
            if (moderator) null else if (level < 162) 72 * 3600L else rules.withinLimit,
            rules.acrossLimit.takeIf { level >= 162 && !moderator })
    }
}

data class MoveOptions(val access: MoveAccess, val timestamp: Long, val topics: Set<String>?, val policy: TopicPolicy) {
    fun issue(move: Move, now: Long): MoveIssue? = access.issue(move, timestamp, now)
        ?: MoveIssue.Create.takeIf { !move.resolution && topics != null && move.to.topic.lowercase() !in topics }
}

/** Re-read both channels. A group can allow renaming in the destination but not the source. */
suspend fun ChatClient.moveOptions(move: Move, rules: MessagePolicy, anchor: Long, confirming: Boolean): MoveOptions {
    val check = MessageCheck(this, rules)
    val source = check.channel(move.from.channel.id)
    val target = check.channel(move.to.channel.id)
    if (source.channel.name != move.from.channel.name || target.channel.name != move.to.channel.name) throw ChatFailure(Problem.Forbidden)
    val access = check.access(source, target)
    if (confirming && move.resolution)
        return MoveOptions(access, anchor, null, target.topics)
    // The chosen anchor may be recent even when older pages prevent moving the entire topic.
    val timestamp = if (move.range == MoveRange.EntireTopic && (access.withinLimit != null || access.acrossLimit != null)) {
        messages(Feed.Chat(move.from), Position.Oldest, 1).messages.firstOrNull()?.takeIf { it.conversation.key == move.from.key }
            ?.timestamp ?: throw ChatFailure(Problem.Forbidden)
    } else anchor
    val existing = if (access.create || !access.post) null else topics(target.channel).mapTo(mutableSetOf()) { it.name.lowercase() }
    return MoveOptions(access, timestamp, existing, target.topics)
}

/** Date anchors fall back to the newest message when no message meets the cutoff. Never offer that fallback. */
internal suspend fun ChatClient.recentStart(move: Move, window: MoveWindow?, choices: MoveOptions, rules: MessagePolicy): MoveStart? {
    val first = window?.first
    val since = choices.access.recentSince(move, rules.now())
    val position = when {
        first != null -> Position.Around(first)
        window == null && since != null && rules.level >= 445 -> Position.Date(since)
        else -> return null
    }
    val page = messages(Feed.Chat(move.from), position, 2)
    val row = page.messages.firstOrNull { it.id == (first ?: page.anchor) && it.conversation.key == move.from.key } ?: return null
    if (choices.access.issue(move.copy(range = MoveRange.FromHere), row.timestamp, rules.now()) != null) return null
    return MoveStart(row.id, row.timestamp)
}
