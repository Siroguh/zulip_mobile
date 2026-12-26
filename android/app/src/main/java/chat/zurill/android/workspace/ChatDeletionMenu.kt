package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal typealias ChatDeletionItem = @Composable (chat: Conversation, anchor: Long?, close: () -> Unit) -> Unit

/** A list can identify a chat even when its latest message isn't in the loaded page. */
internal fun Workspace.deletionReview(chat: Conversation, anchor: Long?, olderDirect: ((Conversation.Direct) -> Long?)? = null): ChatDeletion? {
    if (anchor == null || anchor <= 0 || !mutesLoaded || chat.key in topicMoves ||
        chat is Conversation.Direct && chat.people.any { it.id in mutedUsers }) return null
    val matches = when (val from = screen) {
        is Screen.Thread -> from.chat.key == chat.key && messages.lastOrNull()?.let { it.id == anchor && it.conversation.key == chat.key } == true
        is Screen.Home -> when {
            from.tab == Tab.Channels || from.tab == Tab.Direct && chat !is Conversation.Direct -> false
            olderDirect != null -> from.tab == Tab.Direct && chat is Conversation.Direct && olderDirect(chat) == anchor
            else -> messages.lastOrNull { it.conversation.key == chat.key }?.id == anchor
        }
        is Screen.Topics -> chat is Conversation.Thread && from.channel == chat.channel &&
            topics.any { it.lastMessageId == anchor && it.name == chat.topic }
        is Screen.Results -> from.inbox && (unreads?.rows ?: inboxPage()).any { it.last == anchor && it.chat.key == chat.key }
        else -> false
    }
    return if (matches) ChatDeletion(chat, anchor, visit, permissionVersion) else null
}

/** The review outlives the popup and its lazy row. Never substitute a newer row on confirmation. */
@Composable
internal fun chatDeletionItem(state: Workspace, disconnected: Boolean, check: suspend (ChatDeletion) -> Boolean,
                              dispatch: (Action) -> Unit, olderDirect: ((Conversation.Direct) -> Long?)? = null): ChatDeletionItem {
    var pending by remember(state.visit, state.screen, state.permissionVersion, disconnected) { mutableStateOf<ChatDeletion?>(null) }
    val enabled = state.changing == null && !state.markingRange && !state.sending
    val label = if (state.screen is Screen.Thread) R.string.clear_chat else R.string.delete_chat
    pending?.let { review ->
        if (state.deletionReview(review.chat, review.anchor, olderDirect) != review) LaunchedEffect(review) { pending = null }
        else AlertDialog(onDismissRequest = { pending = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.confirm_chat_deletion), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(destinationLabel(review.chat, labelBots = true), style = type.titleSmall)
                Text(stringResource(if (review.chat is Conversation.Direct) R.string.delete_direct_history else R.string.delete_topic_history))
                Text(stringResource(R.string.chat_deletion_warning))
            } },
            confirmButton = { TextButton({ pending = null; dispatch(Action.DeleteChat(review)) }, enabled = enabled) {
                Text(stringResource(label), color = palette.error)
            } }, dismissButton = { TextButton({ pending = null }) { Text(stringResource(R.string.cancel)) } })
    }
    return { chat, anchor, close ->
        val review = if (disconnected) null else state.deletionReview(chat, anchor, olderDirect)
        if (review != null) key(review) {
            val access by produceState<Result<Boolean>?>(null) {
                value = try { Result.success(check(review)) } catch (e: ChatFailure) {
                    if (e.problem == Problem.Forbidden) Result.success(false) else Result.failure(e)
                }
            }
            when {
                access == null -> LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                access?.isFailure == true -> Text(stringResource(R.string.delete_check_failed), Modifier.padding(12.dp), style = type.bodySmall)
                access?.getOrNull() == true -> DropdownMenuItem(text = { Text(stringResource(label), color = palette.error) },
                    enabled = enabled, onClick = { close(); pending = review })
                else -> Unit
            }
        }
    }
}
