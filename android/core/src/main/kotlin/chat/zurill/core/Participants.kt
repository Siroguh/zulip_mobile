package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

data class Participants(val people: List<Person>, val subscribers: Set<Long>? = null,
                        val before: Long? = null, val limited: Boolean = false)

private suspend fun ChatClient.visibleSubscribers(channel: Channel): Set<Long>? = try {
    subscriberIds(channel.id)
} catch (e: ChatFailure) {
    if (e.problem == Problem.Forbidden) null else throw e
}

/** Load the latest names first, retaining only senders and the next page boundary. */
internal suspend fun ChatClient.participants(chat: Conversation, previous: Participants? = null,
                                             since: Long? = null): Participants {
    if (chat is Conversation.Direct) return Participants((chat.people + me).distinctBy { it.id })
    chat as Conversation.Thread
    val before = previous?.before
    val page = messages(Feed.Chat(chat), before?.let { Position.Before(it) } ?: Position.Latest, historyPageSize)
    currentCoroutineContext().ensureActive()
    if (page.messages.any { it.conversation.key != chat.key || before != null && it.id >= before }) throw ChatFailure(Problem.Server)
    val first = page.messages.firstOrNull()?.id
    val names = page.messages.asReversed().filter { since == null || it.id >= since }.map { it.sender }
    return Participants((previous?.people.orEmpty() + names).distinctBy { it.id },
        if (previous != null) previous.subscribers else if (since == null) visibleSubscribers(chat.channel) else null,
        first?.takeUnless { page.oldest || since != null && it <= since },
        page.historyLimited || first == null && !page.oldest)
}

data class MoveImpact(val move: Move, val merge: Boolean, val missing: List<Person>?, val incomplete: Boolean)

internal suspend fun ChatClient.moveImpact(move: Move, options: MoveOptions, anchor: Message?): MoveImpact? {
    val crossing = move.from.channel.id != move.to.channel.id
    if (move.from.key == move.to.key) return null
    val merge = options.topics?.contains(move.to.topic.lowercase())
        ?: topics(move.to.channel).any { it.name.equals(move.to.topic, ignoreCase = true) }
    if (!crossing) return if (merge) MoveImpact(move, true, emptyList(), false) else null
    val members = visibleSubscribers(move.to.channel) ?: return MoveImpact(move, merge, null, false)
    if (move.range == MoveRange.One && anchor != null) {
        return MoveImpact(move, merge, listOf(anchor.sender).filterNot { it.id in members }, false)
    }
    val since = if (move.range == MoveRange.EntireTopic) 1L else move.messageId
    var page = participants(move.from, since = since)
    // Keep an unusually long topic from tying up a move indefinitely.
    var pages = 1
    while (page.before != null && pages++ < 10) page = participants(move.from, page, since)
    return MoveImpact(move, merge, page.people.filterNot { it.id in members }.sortedBy { it.id }, page.before != null || page.limited)
}
