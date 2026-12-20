package chat.rill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class PostingRules(val post: GroupPermission? = null, val create: GroupPermission? = null, val legacy: Int? = null)

enum class PostingIssue { Checking, Unavailable, Join, ReadOnly, RepliesOnly, Retry }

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
    if (chat !is Conversation.Thread || (screen as? Screen.Thread)?.chat?.key != chat.key) return null
    if (posting != PostingIssue.RepliesOnly) return posting
    if (verifiedExistingTopic || messages.any { it.conversation.key == chat.key }) return null
    return if (loading) PostingIssue.Checking else posting
}

/** Shared only until a registration, role, group or channel change. Subscribed channels
 * already include the grants, so opening another topic needs no extra directory request. */
internal class PostingCheck(private val client: ChatClient) {
    private val actor = MessageCheck(client, MessagePolicy())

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
