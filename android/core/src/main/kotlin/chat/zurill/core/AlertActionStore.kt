package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

sealed interface AlertCommand {
    class Reply(val text: String) : AlertCommand
    data object Read : AlertCommand
}

class AlertAccess(val muted: Set<Long>, val messageLimit: Int, val direct: DirectRules?, val topics: TopicRules,
                  val subscriptions: List<Subscription>)

/** A short-lived store for one authenticated notification. No workspace navigation,
 * composer state or queued retries. The device grants the write only after lookup. */
class AlertActionStore(
    private val client: ChatClient,
    private val access: suspend (AlertTarget, Boolean) -> AlertAccess,
    private val resolve: suspend (AlertTarget, Set<Long>) -> Conversation,
    private val markThrough: suspend (Conversation, Long, suspend () -> Unit) -> Unit,
) {
    suspend fun run(account: WorkspaceId, target: AlertTarget, command: AlertCommand, authorize: suspend () -> Unit) {
        if (client.webOrigin != account.origin || client.me.id != account.userId) throw ChatFailure(Problem.Credentials)
        val reply = command as? AlertCommand.Reply
        if (reply != null && reply.text.isBlank()) throw ChatFailure(Problem.Rejected)
        val rules = access(target, reply != null)
        suspend fun destination(): Conversation {
            val chat = resolve(target, rules.muted)
            val matches = when (chat) {
                is Conversation.Direct -> target.participants == chat.people.map { it.id }.toSet() + account.userId &&
                    chat.people.none { it.id in rules.muted }
                is Conversation.Thread -> target.topic == AlertTarget.topic(chat.channel.id, chat.topic) &&
                    rules.topics.canonical(chat.topic) == chat.topic
            }
            if (!matches) throw ChatFailure(Problem.Forbidden)
            return chat
        }
        val chat = destination()
        if (reply == null) return markThrough(chat, target.message, authorize)
        if (reply.text.messageLength() !in 1..rules.messageLimit) throw ChatFailure(Problem.Rejected)
        val check = PostingCheck(client)
        // The freshly fetched unread message proves this exact conversation exists.
        // A grant to initiate a DM or create a new topic isn't required for a reply.
        when (chat) {
            is Conversation.Direct -> {
                val direct = rules.direct ?: throw ChatFailure(Problem.Forbidden)
                val ids = chat.people.mapTo(mutableSetOf()) { it.id }
                val users = client.organizationUsersById(ids)
                if (ids.any { id -> users.singleOrNull { it.person.id == id }?.let { it.active && !it.deleted && !it.imported } != true } ||
                    check.direct(chat, direct) !in listOf(null, PostingIssue.DirectStart)) throw ChatFailure(Problem.Forbidden)
            }
            is Conversation.Thread -> {
                val joined = rules.subscriptions.singleOrNull { it.channel.id == chat.channel.id && it.channel.name == chat.channel.name }
                    ?: throw ChatFailure(Problem.Forbidden)
                // Wildcards may need an audience review in the composer.
                if (joined.posting.post == null || rules.topics.issue(chat.topic, joined.topics) != null ||
                    wildcard.containsMatchIn(reply.text) || check.issue(chat.channel, joined) !in listOf(null, PostingIssue.RepliesOnly))
                    throw ChatFailure(Problem.Forbidden)
            }
        }
        // Directory/group lookups may have raced a move, deletion or read.
        val current = destination()
        if (current.key != chat.key) throw ChatFailure(Problem.Forbidden)
        authorize()
        currentCoroutineContext().ensureActive()
        client.send(current, reply.text)
    }
}
