package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun TopicMenu(thread: Conversation.Thread, state: Workspace, dispatch: (Action) -> Unit) {
    var menu by remember(thread) { mutableStateOf(false) }
    var deleting by remember(thread) { mutableStateOf(false) }
    val anchor = state.messages.lastOrNull()?.id
    val ready = anchor != null && state.changing == null && !state.sending
    val policy = state.policies[thread.key] ?: TopicVisibility.Default
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.topic_actions)) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = palette.surface,
            shape = MaterialTheme.shapes.large) {
            val policies = listOf(TopicVisibility.Followed to R.string.follow_topic, TopicVisibility.Muted to R.string.mute_topic,
                TopicVisibility.Unmuted to R.string.unmute_topic, TopicVisibility.Default to R.string.default_topic)
            policies.filterNot { it.first == policy }.forEach { (value, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, enabled = state.changing == null,
                    onClick = { menu = false; dispatch(Action.SetVisibility(value)) })
            }
            HorizontalDivider(color = palette.outlineVariant)
            DropdownMenuItem(text = { Text(stringResource(if (thread.resolved) R.string.unresolve else R.string.resolve)) },
                enabled = ready && thread.topic.isNotEmpty(), onClick = { menu = false; dispatch(Action.ToggleResolved) })
            DropdownMenuItem(text = { Text(stringResource(R.string.move_topic)) }, enabled = ready,
                onClick = { menu = false; anchor?.let { dispatch(Action.StartMove(it, MoveRange.EntireTopic)) } })
            DropdownMenuItem(text = { Text(stringResource(R.string.delete_topic), color = palette.error) }, enabled = ready,
                onClick = { menu = false; deleting = true })
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.delete_topic), style = type.titleLarge) },
        text = { Text(stringResource(R.string.confirm_delete_topic, destinationLabel(thread))) },
        confirmButton = { TextButton({ deleting = false; dispatch(Action.DeleteTopic) }, enabled = ready) {
            Text(stringResource(R.string.delete_topic), color = palette.error)
        } }, dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Option(value: Boolean, label: Int, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled, Role.Checkbox, onValueChange = change).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(value, null, enabled = enabled)
        Text(stringResource(label), style = type.bodyMedium)
    }
}

@Composable
internal fun MoveDialog(editor: MoveEditor, state: Workspace, dispatch: (Action) -> Unit) {
    val move = editor.move
    val enabled = state.changing == null && !state.sending
    val target = move.to
    val changed = target.topic != move.from.topic || target.channel.id != move.from.channel.id
    fun close() = dispatch(Action.CancelMove)
    fun edit(next: Move) = dispatch(Action.EditMove(next))
    var channelMenu by remember { mutableStateOf(false) }
    var rangeMenu by remember { mutableStateOf(false) }
    val labels = mapOf(MoveRange.One to R.string.this_message, MoveRange.FromHere to R.string.from_here,
        MoveRange.EntireTopic to R.string.whole_topic)
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.move_messages), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(destinationLabel(move.from), style = type.titleSmall)
            Box {
                ActionButton(stringResource(labels.getValue(move.range)), enabled, secondary = true) { rangeMenu = true }
                DropdownMenu(expanded = rangeMenu, onDismissRequest = { rangeMenu = false }, containerColor = palette.surface) {
                    labels.forEach { (range, label) ->
                        DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                            rangeMenu = false
                            edit(move.copy(range = range))
                        })
                    }
                }
            }
            Box {
                ActionButton("#${target.channel.name}", enabled && editor.channels.isNotEmpty(), secondary = true) { channelMenu = true }
                DropdownMenu(expanded = channelMenu, onDismissRequest = { channelMenu = false }, containerColor = palette.surface) {
                    editor.channels.forEach { channel ->
                        DropdownMenuItem(text = { Text("#${channel.name}") }, onClick = {
                            channelMenu = false
                            edit(move.copy(to = target.copy(channel = channel)))
                        })
                    }
                }
            }
            Field(target.topic, { edit(move.copy(to = target.copy(topic = it))) }, stringResource(R.string.topic_name), enabled = enabled)
            if (target.channel.id != move.from.channel.id) Text(stringResource(R.string.move_audience), style = type.bodySmall)
            Option(move.notifyOld, R.string.notify_old, enabled) { edit(move.copy(notifyOld = it)) }
            Option(move.notifyNew, R.string.notify_new, enabled) { edit(move.copy(notifyNew = it)) }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton({ dispatch(Action.ConfirmMove) }, enabled = enabled && changed) {
            Text(stringResource(R.string.move))
        } }, dismissButton = { TextButton(::close, enabled = enabled) { Text(stringResource(R.string.cancel)) } })
}
