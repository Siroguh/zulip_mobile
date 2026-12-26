package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class PostingRules(val post: GroupPermission? = null, val create: GroupPermission? = null, val legacy: Int? = null)

enum class PostingIssue { Checking, Unavailable, Join, ReadOnly, RepliesOnly, DirectDenied, DirectStart, DirectHistory, Retry }

/** An authorizer can be any participant, including the sender. Only the sender's
 * initiation grant matters for the first message to this exact set of people. */
data class DirectRules(val authorize: GroupPermission? = null, val start: GroupPermission? = null, val legacy: Int? = null) {
    fun issue(me: Long, chat: Conversation.Direct, groups: GroupDirectory): PostingIssue? {
        if (chat.people.all { it.id == me }) return null
        if (legacy == 1) return null
        if (legacy == 2) return PostingIssue.DirectDenied
        if (authorize == null || start == null) return PostingIssue.Retry
        fun incomplete(group: GroupPermission) = group.groups.any { id -> groups.closure(id).any { it !in groups.groups } }
        if (!groups.allows(authorize, me) && chat.people.none { groups.allows(authorize, it.id) })
            return if (incomplete(authorize)) PostingIssue.Retry else PostingIssue.DirectDenied
        if (groups.allows(start, me)) return null
        return if (incomplete(start)) PostingIssue.Retry else PostingIssue.DirectStart
    }
}

internal fun Page.provesEmpty() = messages.isEmpty() && oldest && newest && !historyLimited

val Screen.channelContext: Channel? get() = when (this) {
    is Screen.Thread -> (chat as? Conversation.Thread)?.channel
    is Screen.Topics -> channel
    is Screen.Timeline -> channel
    else -> null
}

/** Being able to reply to a particular topic doesn't grant permission to start another. */
fun Workspace.newTopicIssue(channel: Channel): PostingIssue? {
    if (screen.channelContext != channel || subscriptions[channel.id]?.channel != channel) return PostingIssue.Unavailable
    if (!mutesLoaded) return PostingIssue.Checking
    return posting
}

/** A restricted topic creator can still reply, including in general chat. Never use a
 * filtered list of visible messages to decide whether the conversation already exists. */
fun Workspace.postingIssue(chat: Conversation?): PostingIssue? {
    if (chat == null || (screen as? Screen.Thread)?.chat?.key != chat.key) return null
    if (chat is Conversation.Direct) {
        if (posting != PostingIssue.DirectStart) return posting
        if (messages.any { it.conversation.key == chat.key }) return null
        if (loading) return PostingIssue.Checking
        return if (verifiedEmptyDirect) PostingIssue.DirectStart else PostingIssue.DirectHistory
    }
    if (posting != PostingIssue.RepliesOnly) return posting
    if (verifiedExistingTopic || messages.any { it.conversation.key == chat.key }) return null
    return if (loading) PostingIssue.Checking else posting
}

/** Shared only until a registration, role, group or channel change. Subscribed channels
 * already include the grants, so opening another topic needs no extra directory request. */
internal class PostingCheck(private val client: ChatClient) {
    private val actor = MessageCheck(client, MessagePolicy())
    private var directGroups: GroupDirectory? = null
    private val bots = mutableMapOf<Long, Boolean>()

    suspend fun direct(chat: Conversation.Direct, rules: DirectRules?): PostingIssue? {
        val me = client.me.id
        if (rules == null || chat.people.all { it.id == me }) return null
        val needsGroups = rules.authorize?.let { grant -> grant.groups.isNotEmpty() && me !in grant.users &&
            chat.people.none { it.id in grant.users } } == true || rules.start?.let { me !in it.users && it.groups.isNotEmpty() } == true
        val directory = if (!needsGroups) GroupDirectory(emptyMap(), emptyList()) else directGroups ?: run {
            val groups = client.permissionGroups()
            currentCoroutineContext().ensureActive()
            GroupDirectory(groups.associateBy { it.id }, emptyList()).also { directGroups = it }
        }
        val issue = rules.issue(me, chat, directory) ?: return null
        // Only fetch account types when an exception could change the decision.
        val ids = chat.people.mapTo(mutableSetOf()) { it.id } + me
        val missing = ids - bots.keys
        if (missing.isNotEmpty()) {
            val users = client.organizationUsersById(missing)
            currentCoroutineContext().ensureActive()
            for (user in users) if (user.person.id in missing && user.role != UserRole.Unknown)
                bots[user.person.id] = user.role == UserRole.Bot
        }
        return when {
            bots[me] == true || chat.people.all { bots[it.id] == true } -> null
            bots[me] == null || chat.people.none { bots[it.id] == false } -> PostingIssue.Retry
            else -> issue
        }
    }

    suspend fun directDestination(chat: Conversation.Direct, rules: DirectRules?): PostingIssue? {
        val issue = direct(chat, rules)
        if (issue != PostingIssue.DirectStart) return issue
        val page = client.messages(Feed.Chat(chat), Position.Latest, 1)
        return when {
            page.messages.any { it.conversation.key == chat.key } -> null
            page.provesEmpty() -> PostingIssue.DirectStart
            else -> PostingIssue.DirectHistory
        }
    }

    private suspend fun legacy(policy: Int): Boolean {
        if (policy == 1) return true
        val role = actor.role()
        val admin = role == UserRole.Owner || role == UserRole.Administrator
        val moderator = admin || role == UserRole.Moderator
        return when (policy) {
            2 -> admin
            3 -> moderator || actor.directory().groups.values.any {
                it.system && it.name == "role:fullmembers" && client.me.id in it.members
            }
            4 -> moderator
            else -> false
        }
    }

    suspend fun issue(channel: Channel, subscription: Subscription?): PostingIssue? {
        val info = if (subscription == null) client.channelInfo(channel.id) else null
        currentCoroutineContext().ensureActive()
        if (info != null && info.channel.id != channel.id) return PostingIssue.Unavailable
        val rules = subscription?.posting ?: requireNotNull(info).posting
        if (rules.post != null) {
            if (!actor.allows(rules.post)) return PostingIssue.ReadOnly
        } else if (rules.legacy != null && !legacy(rules.legacy)) return PostingIssue.ReadOnly
        if (info != null && !info.webPublic) {
            if (actor.role() == UserRole.Guest) return PostingIssue.Join
            if (info.channel.private && (!info.sharedHistory ||
                    !actor.allows(info.permissions.subscribe) && !actor.allows(info.permissions.add))) return PostingIssue.Join
        }
        return if (rules.create != null && !actor.allows(rules.create)) PostingIssue.RepliesOnly else null
    }

    /** Scheduled edits and forwarded drafts may target a conversation outside the loaded page. */
    suspend fun issue(chat: Conversation.Thread, subscription: Subscription?): PostingIssue? {
        val issue = issue(chat.channel, subscription)
        return if (issue == PostingIssue.RepliesOnly) replyIssue(chat) else issue
    }

    suspend fun replyIssue(chat: Conversation.Thread): PostingIssue? = PostingIssue.RepliesOnly.takeUnless {
        client.topics(chat.channel).any { topicKey(chat.channel.id, it.name) == chat.key }
    }
}
