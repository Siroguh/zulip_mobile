package chat.zurill.core

enum class MoveRange { One, FromHere, EntireTopic }

/** Delete-topic is an organization administrator endpoint, independent of message deletion groups. */
data class TopicDeletion(val thread: Conversation.Thread, val anchor: Long, val version: Long)

fun Workspace.topicDeletion(): TopicDeletion? {
    val thread = (screen as? Screen.Thread)?.chat as? Conversation.Thread ?: return null
    val anchor = messages.lastOrNull()?.takeIf { it.conversation.key == thread.key } ?: return null
    if (thread.key in topicMoves || thread.topic == topicRules.emptyLabel && thread.topic.isNotEmpty()) return null
    return TopicDeletion(thread, anchor.id, permissionVersion)
}

/** Queue events identify channels by ID. Verify a moved message before opening the destination. */
data class TopicMove(val from: String, val channel: Long, val topic: String, val anchor: Long, val range: MoveRange) {
    val to get() = topicKey(channel, topic)
}

data class MoveReview(val move: TopicMove, val destination: Conversation.Thread? = null, val problem: Problem? = null,
                      val checking: Boolean = true)

internal suspend fun ChatClient.movedTopic(move: TopicMove): Conversation.Thread {
    val chat = messageConversation(move.anchor) as? Conversation.Thread ?: throw ChatFailure(Problem.Forbidden)
    if (chat.key != move.to) throw ChatFailure(Problem.Forbidden)
    val channel = channelInfo(move.channel).channel
    if (channel.id != move.channel) throw ChatFailure(Problem.Forbidden)
    return chat.copy(channel = channel)
}

/** Follow consecutive renames, including across batches. A move back to the original topic
 * cancels the detour. Keep only routes relevant to open screens and local compositions. */
internal fun Map<String, TopicMove>.redirects(moves: List<TopicMove>, watched: Set<String>): Map<String, TopicMove> {
    val pending = filterKeys { it in watched }.toMutableMap()
    for (move in moves) {
        for ((key, previous) in pending.toMap()) if (previous.to == move.from) {
            if (move.to == key) pending.remove(key)
            else pending[key] = move.copy(from = key, range = if (previous.range == MoveRange.FromHere) previous.range else move.range)
        }
        if (move.from in watched) pending[move.from] = move
    }
    return pending
}

enum class TopicVisibility { Default, Muted, Unmuted, Followed }

fun topicKey(channelId: Long, name: String) = "channel:$channelId:${name.lowercase()}"

/** Messages carry the channel ID and name. Only a matching subscription supplies privacy. */
internal fun Channel.withPrivacy(subscriptions: Map<Long, Subscription>): Channel {
    val joined = subscriptions[id]?.channel ?: return this
    return if (joined.id == id && joined.name == name && joined.private != private) joined else this
}

internal fun List<Message>.withChannelPrivacy(subscriptions: Map<Long, Subscription>): List<Message> =
    if (subscriptions.isEmpty()) this else replacingEach { it.withChannelPrivacy(subscriptions) }

internal fun List<MessageUpdate>.resolveArrivals(subscriptions: Map<Long, Subscription>): List<MessageUpdate> {
    var changed: MutableList<MessageUpdate>? = null
    for ((index, update) in withIndex()) if (update is MessageUpdate.New) {
        val resolved = update.message.withChannelPrivacy(subscriptions)
        if (resolved === update.message) continue
        if (changed == null) changed = toMutableList()
        changed[index] = update.copy(message = resolved)
    }
    return changed ?: this
}

/** Display names are never conversation keys, narrow operands or wire topics. */
data class TopicRules(
    val emptyLabel: String? = null,
    val allowEmpty: Boolean? = null,
    val limit: Int = 60,
    val noTopicAlias: Boolean = false,
    val summarize: GroupPermission? = null,
) {
    fun canonical(input: String): String {
        val name = input.trim()
        return if (name == emptyLabel || noTopicAlias && name == "(no topic)") "" else name
    }

    fun issue(input: String, policy: TopicPolicy): TopicIssue? {
        val name = canonical(input)
        return when {
            name.isEmpty() && (policy == TopicPolicy.RequireName || policy == TopicPolicy.Inherit && allowEmpty == false) -> TopicIssue.Required
            name.isNotEmpty() && policy == TopicPolicy.GeneralOnly -> TopicIssue.GeneralOnly
            name.codePointCount(0, name.length) > limit -> TopicIssue.TooLong
            else -> null
        }
    }
}

enum class TopicIssue { Required, GeneralOnly, TooLong }

fun Workspace.topicPolicy(channel: Channel) = subscriptions[channel.id]?.topics ?: TopicPolicy.Inherit

fun Workspace.topicIssue(chat: Conversation?): TopicIssue? {
    if (chat !is Conversation.Thread) return null
    // An unsubscribed public channel can override the organization default.
    val policy = subscriptions[chat.channel.id]?.topics ?: TopicPolicy.AllowEmpty
    return topicRules.issue(chat.topic, policy)
}

fun Workspace.destination(move: Move): Conversation.Thread? {
    val to = move.to.copy(topic = topicRules.canonical(move.to.topic))
    if (move.from.channel.id == to.channel.id && move.from.topic == to.topic) return null
    return to.takeIf { topicIssue(it) == null }
}

data class Move(
    val messageId: Long,
    val from: Conversation.Thread,
    val to: Conversation.Thread,
    val range: MoveRange,
    val notifyOld: Boolean = false,
    val notifyNew: Boolean = true,
)

interface TopicClient {
    suspend fun summarize(thread: Conversation.Thread): MessageBody
    suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility)
    suspend fun move(move: Move)
    suspend fun deleteTopic(thread: Conversation.Thread)
}

data class MoveWindow(val first: Long?, val allowed: Long? = null, val total: Long? = null)
class MoveDeadline(val window: MoveWindow) : Exception()
data class MoveStart(val id: Long, val timestamp: Long)
data class MoveEditor(val move: Move, val channels: List<Channel> = emptyList(), val deadline: MoveWindow? = null,
                      val start: MoveStart? = null, val finding: Boolean = false, val source: MessageMove? = null,
                      val impact: MoveImpact? = null)

private val String.resolvedTopic get() = startsWith("✔ ")
val Topic.resolved get() = name.resolvedTopic
val Conversation.Thread.resolved get() = topic.resolvedTopic
fun Conversation.Thread.toggleResolved() = copy(topic = if (resolved) topic.trimStart('✔', ' ') else "✔ $topic")

fun Workspace.topicOrder(channel: Channel, preferences: PreferenceState): Setting.TopicOrder {
    val default = preferences.topicOrder ?: return Setting.TopicOrder.Recent
    return subscriptions[channel.id]?.options?.topicOrder ?: default
}

/** Use the same activity ranking in the list and when selecting the first eligible (unread) topic. */
fun List<Topic>.orderedBy(order: Setting.TopicOrder): List<Topic> {
    // The server and incremental topic merges normally already use descending activity.
    var active = Long.MAX_VALUE
    var resolved: Long? = null
    var split = false
    for (topic in this) {
        val done = order == Setting.TopicOrder.ResolvedLast && topic.resolved
        val previous = if (done) resolved ?: Long.MAX_VALUE else active
        if (topic.lastMessageId > previous) return sortedWith(
            compareBy<Topic> { order == Setting.TopicOrder.ResolvedLast && it.resolved }.thenByDescending { it.lastMessageId }
        )
        if (done) resolved = topic.lastMessageId else {
            active = topic.lastMessageId
            if (resolved != null) split = true
        }
    }
    if (!split) return this
    return buildList(size) {
        this@orderedBy.filterNotTo(this) { it.resolved }
        this@orderedBy.filterTo(this) { it.resolved }
    }
}
