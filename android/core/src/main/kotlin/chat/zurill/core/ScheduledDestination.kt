package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class ScheduleConflict { Changed, Unconfirmed }

fun SavedFeatures.canChangeDestination(item: Delivery) = level >= 184 && item.target is DeliveryTarget.Message &&
    (item.id ?: 0) > 0

internal fun Delivery.sameDestination(to: Conversation?): Boolean {
    val from = (target as? DeliveryTarget.Message)?.chat ?: return false
    return if (from is Conversation.Direct) from.key == to?.key else from == to
}

fun Workspace.acceptsScheduledDestination(chat: Conversation) = mutesLoaded && when (chat) {
    is Conversation.Direct -> chat.people.all { it.id > 0 && it.id !in mutedUsers }
    is Conversation.Thread -> subscriptions[chat.channel.id]?.channel == chat.channel && chat.channel.id > 0 &&
        topicRules.canonical(chat.topic) == chat.topic && topicIssue(chat) == null &&
        chat.key !in topicMoves && deletingTopic != chat.key
}

/** A lost PATCH response can still mean the audience changed. Read the actual schedule once;
 * keep the editor for copying if the reviewed result cannot be established. */
internal suspend fun ChatClient.saveDestination(state: ScheduleState, original: Delivery, item: Delivery): ScheduleState {
    val problem = try {
        changeDestination(original, item)
        null
    } catch (e: Exception) {
        (e as? ChatFailure)?.problem ?: Problem.Server
    }
    currentCoroutineContext().ensureActive()
    val rows = try {
        pending(ScheduleKind.Messages).sortedBy(Delivery::at)
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        return state.copy(conflict = ScheduleConflict.Unconfirmed)
    }
    val actual = rows.singleOrNull { it.id == item.id }
    val expected = item.copy(failed = false)
    return when {
        expected.matches(actual) -> state.copy(editing = null, items = rows, focus = item.id, posting = null)
        original.matches(actual) -> state.copy(problem = problem ?: Problem.Server)
        else -> state.copy(conflict = ScheduleConflict.Unconfirmed)
    }
}
