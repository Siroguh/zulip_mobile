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

internal val LocalEmptyTopic = compositionLocalOf { "" }

private enum class DeleteCheck { Pending, Allowed, Denied, Failed }

@Composable
internal fun TopicIssue.label(rules: TopicRules) = when (this) {
    TopicIssue.Required -> stringResource(R.string.channel_requires_topic)
    TopicIssue.GeneralOnly -> stringResource(R.string.channel_general_only, LocalEmptyTopic.current)
    TopicIssue.TooLong -> stringResource(R.string.topic_too_long, rules.limit)
}

@Composable
internal fun ConversationMenu(state: Workspace, channels: Channels, views: NavigationViews, viewState: ViewState,
                              featureLevel: Int, inbox: Inbox?, canDelete: suspend (TopicDeletion) -> Boolean, dispatch: (Action) -> Unit) {
    val screen = state.screen
    val thread = (screen as? Screen.Thread)?.chat as? Conversation.Thread
    var menu by remember(screen) { mutableStateOf(false) }
    val review = state.topicDeletion()
    var deleting by remember(screen, review) { mutableStateOf(false) }
    var jumping by remember(screen) { mutableStateOf(false) }
    var read by remember(screen) { mutableStateOf<Boolean?>(null) }
    val anchor = state.messages.lastOrNull()?.id
    val links = LocalConversationLinks.current
    val copy = rememberCopyLink()
    val available = state.changing == null && !state.markingRange
    val ready = anchor != null && available && !state.sending
    val policy = state.policies[thread?.key] ?: TopicVisibility.Default
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(if (thread == null) R.string.view_actions else R.string.topic_actions)) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = palette.surface,
            shape = MaterialTheme.shapes.large) {
            if (menu && inbox?.rows?.any { it.chat.key != (screen as? Screen.Thread)?.chat?.key } == true &&
                (screen is Screen.Thread || screen is Screen.Home || screen is Screen.Results && screen.inbox)) {
                DropdownMenuItem(text = { Text(stringResource(R.string.next_unread)) },
                    onClick = { menu = false; dispatch(Action.NextUnread) })
            }
            if (screen is Screen.Home || screen is Screen.Results || screen is Screen.Timeline) {
                DropdownMenuItem(text = { Text(stringResource(R.string.views)) }, onClick = { menu = false; views.open() })
            }
            if (screen is Screen.Results && !screen.query.anchored && viewState.configured != null) {
                val existing = viewState.items.firstOrNull { it.query == screen.query }
                val fragment = existing?.fragment ?: screen.query.viewFragment(state.channels)
                val known = existing != null || viewState.items.any { it.fragment == fragment }
                DropdownMenuItem(text = { Text(stringResource(when {
                    fragment == null -> R.string.view_needs_ids
                    known -> R.string.edit_view
                    else -> R.string.save_view
                })) }, enabled = fragment != null && !viewState.loading,
                    onClick = { menu = false; if (fragment != null) views.edit(fragment) })
            }
            val channel = (screen as? Screen.Topics)?.channel ?: thread?.channel
            if (channel != null) DropdownMenuItem(text = { Text(stringResource(R.string.channel_feed)) },
                onClick = { menu = false; dispatch(Action.OpenFeed(channel)) })
            (thread?.channel ?: (screen as? Screen.Timeline)?.channel)?.let { source ->
                if (source.id in state.subscriptions) DropdownMenuItem(text = { Text(stringResource(R.string.channel_topics)) },
                    onClick = { menu = false; dispatch(Action.OpenChannel(source)) })
            }
            if (screen is Screen.Topics) DropdownMenuItem(text = { Text(stringResource(R.string.channel_info)) },
                onClick = { menu = false; channels.details(screen.channel, joined = true) })
            if (screen is Screen.Topics) DropdownMenuItem(text = { Text(stringResource(R.string.channel_preferences)) },
                onClick = { menu = false; channels.options(screen.channel) })
            if (screen is Screen.Thread && screen.chat is Conversation.Direct) DropdownMenuItem(
                text = { Text(stringResource(R.string.new_group_with)) }, onClick = { menu = false; dispatch(Action.NewGroup) })
            links.url(screen, anchor)?.let { url ->
                val label = when {
                    screen is Screen.Topics || screen is Screen.Timeline -> R.string.copy_channel_link
                    thread != null -> R.string.copy_topic_link
                    else -> R.string.copy_dm_link
                }
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = { menu = false; copy(url) })
            }
            if (screen is Screen.Thread || screen is Screen.Timeline || screen is Screen.Results && !screen.inbox && featureLevel >= 445) {
                DropdownMenuItem(text = { Text(stringResource(R.string.jump_to)) }, enabled = available && !state.sending,
                    onClick = { menu = false; jumping = true })
            }
            if (screen is Screen.Results && !screen.query.canMarkRange) return@DropdownMenu
            DropdownMenuItem(text = { Text(stringResource(R.string.mark_all_read)) }, enabled = available,
                onClick = { menu = false; read = true })
            if (screen !is Screen.Home) DropdownMenuItem(text = { Text(stringResource(R.string.mark_all_unread)) }, enabled = available,
                onClick = { menu = false; read = false })
            if (thread == null) return@DropdownMenu
            HorizontalDivider(color = palette.outlineVariant)
            val policies = listOf(TopicVisibility.Followed to R.string.follow_topic, TopicVisibility.Muted to R.string.mute_topic,
                TopicVisibility.Unmuted to R.string.unmute_topic, TopicVisibility.Default to R.string.default_topic)
            policies.filterNot { it.first == policy }.forEach { (value, label) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, enabled = available,
                    onClick = { menu = false; dispatch(Action.SetVisibility(value)) })
            }
            HorizontalDivider(color = palette.outlineVariant)
            DropdownMenuItem(text = { Text(stringResource(if (thread.resolved) R.string.unresolve else R.string.resolve)) },
                enabled = ready && thread.topic.isNotEmpty() && state.topicIssue(thread.toggleResolved()) == null,
                onClick = { menu = false; dispatch(Action.ToggleResolved) })
            DropdownMenuItem(text = { Text(stringResource(R.string.move_topic)) }, enabled = ready,
                onClick = { menu = false; anchor?.let { dispatch(Action.StartMove(it, MoveRange.EntireTopic)) } })
            if (menu && review != null) key(review) {
                val access by produceState(DeleteCheck.Pending) {
                    value = try {
                        if (canDelete(review)) DeleteCheck.Allowed else DeleteCheck.Denied
                    } catch (e: ChatFailure) {
                        if (e.problem == Problem.Forbidden) DeleteCheck.Denied else DeleteCheck.Failed
                    }
                }
                when (access) {
                    DeleteCheck.Allowed -> DropdownMenuItem(text = { Text(stringResource(R.string.delete_topic), color = palette.error) }, enabled = ready,
                        onClick = { menu = false; deleting = true })
                    DeleteCheck.Denied -> Unit
                    DeleteCheck.Pending -> LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                    DeleteCheck.Failed -> Text(stringResource(R.string.delete_check_failed), Modifier.padding(12.dp), style = type.bodySmall)
                }
            }
        }
    }
    if (jumping) JumpDialog(screen !is Screen.Results, featureLevel >= 445, { jumping = false }, dispatch)
    read?.let { value ->
        val scope = when (screen) {
            is Screen.Topics -> "#${screen.channel.name}"
            is Screen.Timeline -> screen.channel?.let { stringResource(R.string.whole_channel, it.name) } ?: stringResource(R.string.combined_feed)
            is Screen.Results -> screen.query.scope?.let { "${destinationLabel(it)} · ${screen.query.text}" } ?: screen.query.text
            is Screen.Thread -> destinationLabel(screen.chat)
            else -> stringResource(R.string.whole_organization)
        }
        AlertDialog(onDismissRequest = { read = null }, containerColor = palette.surface,
            title = { Text(stringResource(if (value) R.string.mark_all_read else R.string.mark_all_unread), style = type.titleLarge) },
            text = { Text(stringResource(R.string.range_scope, scope)) },
            confirmButton = { TextButton({ read = null; dispatch(Action.MarkRange(value)) }, enabled = available) {
                Text(stringResource(R.string.continue_label))
            } }, dismissButton = { TextButton({ read = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (deleting && review != null) AlertDialog(onDismissRequest = { deleting = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.delete_topic), style = type.titleLarge) },
        text = { Text(stringResource(R.string.confirm_delete_topic, destinationLabel(review.thread))) },
        confirmButton = { TextButton({ deleting = false; dispatch(Action.DeleteTopic(review)) }, enabled = ready) {
            Text(stringResource(R.string.delete_topic), color = palette.error)
        } }, dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun Option(value: Boolean, label: Int, enabled: Boolean, change: (Boolean) -> Unit) {
    Option(value, stringResource(label), enabled, change)
}

@Composable
internal fun Option(value: Boolean, label: String, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().toggleable(value, enabled, Role.Checkbox, onValueChange = change).heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Checkbox(value, null, enabled = enabled)
        Text(label, style = type.bodyMedium)
    }
}

@Composable
internal fun MoveDialog(editor: MoveEditor, state: Workspace, dispatch: (Action) -> Unit) {
    val move = editor.move
    val enabled = state.changing == null && !state.sending
    val target = move.to
    val destination = state.destination(move)
    val issue = state.topicIssue(target)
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
                            val name = if (state.topicPolicy(channel) == TopicPolicy.GeneralOnly) "" else target.topic
                            edit(move.copy(to = Conversation.Thread(channel, name)))
                        })
                    }
                }
            }
            Field(target.topic, { edit(move.copy(to = target.copy(topic = it))) }, stringResource(R.string.topic_name), enabled = enabled)
            if (issue != null) Text(issue.label(state.topicRules), style = type.bodySmall, color = palette.error)
            else if (destination?.topic == "") Text(destinationLabel(destination), style = type.bodySmall)
            if (target.channel.id != move.from.channel.id) Text(stringResource(R.string.move_audience), style = type.bodySmall)
            Option(move.notifyOld, R.string.notify_old, enabled) { edit(move.copy(notifyOld = it)) }
            Option(move.notifyNew, R.string.notify_new, enabled) { edit(move.copy(notifyNew = it)) }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton({ dispatch(Action.ConfirmMove) }, enabled = enabled && destination != null) {
            Text(stringResource(R.string.move))
        } }, dismissButton = { TextButton(::close, enabled = enabled) { Text(stringResource(R.string.cancel)) } })
}
