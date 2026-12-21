package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.delay

@Composable
internal fun Reactions(message: Message, me: Person, busy: Boolean, names: Map<Long, Person>, dispatch: (Action) -> Unit) {
    val muted = LocalMutedUsers.current
    val you = stringResource(R.string.you)
    FlowRow(Modifier.padding(top = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        message.reactions.groupBy { it.emoji.key }.values.forEach { votes ->
            val mine = votes.firstOrNull { it.userId == me.id }
            val emoji = (mine ?: votes.first()).emoji
            val label = stringResource(if (mine == null) R.string.add_reaction else R.string.remove_reaction, emoji.name)
            Surface(onClick = { dispatch(Action.ChangeMessage(message.id, MessageChange.React(emoji, mine == null))) },
                modifier = Modifier.semantics { contentDescription = label }, shape = control,
                enabled = !busy && (mine != null || LocalEmoji.current.find(emoji)?.inactive != true),
                color = palette.surfaceContainer, border = BorderStroke(1.dp, if (mine != null) palette.secondary else palette.outlineVariant)) {
                Row(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    EmojiLabel(emoji)
                    val showNames = message.inlineReactions() && votes.all { it.userId !in muted && it.userId in names }
                    val text = if (showNames) votes.map { if (it.userId == me.id) you else names.getValue(it.userId).displayName() }.joinToString()
                        else votes.size.toString()
                    Text(text, style = type.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}

internal enum class MessagePopup { Menu, Reaction, Delete, Move }

@Composable
internal fun policyTime(rules: MessagePolicy, timestamp: Long): Long {
    val now by produceState(rules.now(), rules, timestamp) {
        value = rules.now()
        val within = if (rules.level < 162) 72 * 3600L else rules.move.withinLimit
        for (limit in listOfNotNull(rules.editLimit, rules.deleteLimit, within, rules.move.acrossLimit).sorted()) {
            val remaining = timestamp + limit - rules.now()
            if (remaining > 0) delay(remaining * 1000)
            value = rules.now()
        }
    }
    return now
}

@Composable
internal fun MessageMenu(message: Message, me: Person, inFeed: Boolean, busy: Boolean, dispatch: (Action) -> Unit, report: (() -> Unit)?,
                         canHideLinkPreviews: Boolean, rules: MessagePolicy, version: Long, checkAccess: suspend (Message) -> MessageAccess,
                         reply: ((Reply) -> Unit)?, unreadFrom: (() -> Unit)?, context: () -> Unit,
                         popup: MessagePopup?, show: (MessagePopup?) -> Unit) {
    if (popup == MessagePopup.Move) {
        var retry by remember { mutableIntStateOf(0) }
        var problem by remember(version, retry) { mutableStateOf<Problem?>(null) }
        var progress by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(250); progress = true }
        LaunchedEffect(version, retry, message.conversation) {
            try {
                val source = checkAccess(message).move
                if (source != null && source.movable(rules.now())) {
                    show(null)
                    dispatch(Action.MoveMessage(source))
                } else problem = Problem.Forbidden
            } catch (e: ChatFailure) { problem = e.problem }
        }
        if (progress || problem != null) AlertDialog(onDismissRequest = { show(null) }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.move_messages), style = type.titleLarge) },
            text = { problem?.let { ProblemText(it) } ?: LinearProgressIndicator(Modifier.fillMaxWidth()) },
            confirmButton = { if (problem != null) TextButton({ retry++ }) { Text(stringResource(R.string.retry)) } },
            dismissButton = { TextButton({ show(null) }) { Text(stringResource(R.string.cancel)) } })
    }
    var permissions by remember(version, message.id, message.conversation, popup) { mutableStateOf<MessageAccess?>(null) }
    val access = permissions?.delete
    var failed by remember(version, message.id) { mutableStateOf(false) }
    val checking = popup == MessagePopup.Menu || popup == MessagePopup.Delete
    val now = if (checking) policyTime(rules, message.timestamp) else 0L
    if (checking) LaunchedEffect(version, message.id, message.conversation, popup) {
        permissions = null
        failed = false
        try { permissions = checkAccess(message) } catch (_: ChatFailure) { failed = true }
    }
    val canDelete = rules.deletable(message, access ?: DeleteAccess.None, now)
    val copy = rememberCopyMessageLink()
    fun apply(change: MessageChange) {
        show(null)
        dispatch(Action.ChangeMessage(message.id, change))
    }
    fun inspect(detail: Detail) {
        show(null)
        dispatch(Action.Inspect(message.id, detail))
    }
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.actions_for, message.sender.displayName())) { show(MessagePopup.Menu) }
        DropdownMenu(expanded = popup == MessagePopup.Menu, onDismissRequest = { show(null) },
            shape = MaterialTheme.shapes.large, containerColor = palette.surface) {
            @Composable fun item(label: Int, click: () -> Unit) {
                DropdownMenuItem(text = { Text(stringResource(label), style = type.bodyLarge,
                    color = if (label == R.string.delete_message) palette.error else palette.onSurface) },
                    enabled = !busy, onClick = click)
            }
            Text(LocalClock.current.exact(message.timestamp), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = type.labelMedium, color = palette.onSurfaceVariant)
            HorizontalDivider(color = palette.outlineVariant)
            item(R.string.react) { show(MessagePopup.Reaction) }
            if ((access != null || failed) && access != DeleteAccess.Unavailable && rules.editable(message, me.id, now) &&
                !message.conversation.mutedDirect(LocalMutedUsers.current)) item(R.string.edit_message) { inspect(Detail.Edit) }
            if (rules.canInspect(message, me.id, Detail.Reactions)) item(R.string.see_reactions) { inspect(Detail.Reactions) }
            item(if (message.starred) R.string.unstar else R.string.star) { apply(MessageChange.Star(!message.starred)) }
            if (reply != null) {
                item(R.string.reply) { show(null); reply(Reply.Conversation) }
                val direct = message.conversation as? Conversation.Direct
                if (direct?.people?.singleOrNull()?.id != message.sender.id) {
                    item(if (message.sender.id == me.id) R.string.message_yourself else R.string.reply_privately) { show(null); reply(Reply.Sender) }
                }
                if (direct == null && message.sender.id != me.id) item(R.string.reply_mention) { show(null); reply(Reply.Mention) }
            }
            if (inFeed) item(R.string.open_link) { show(null); dispatch(Action.Open(message.conversation, message.id)) }
            if (reply != null) item(R.string.view_in_context) { show(null); context() }
            if (!message.conversation.mutedDirect(LocalMutedUsers.current)) item(R.string.quote) { inspect(Detail.Quote) }
            if (!message.collapsed && message.sender.id !in LocalMutedUsers.current && !message.conversation.mutedDirect(LocalMutedUsers.current)) {
                item(R.string.forward_message) { show(null); dispatch(Action.SelectMessages(message.id, forward = true)) }
                item(R.string.select_messages) { show(null); dispatch(Action.SelectMessages(message.id)) }
            }
            item(R.string.copy_message_link) { show(null); copy(message) }
            item(R.string.view_profile) { show(null); dispatch(Action.ViewProfile(message.sender)) }
            if (LocalSavedFeatures.current.reminders) item(R.string.remind_me) { show(null); dispatch(Action.Remind(message.id)) }
            item(if (message.collapsed) R.string.expand_message else R.string.collapse_message) {
                apply(MessageChange.Collapse(!message.collapsed))
            }
            if (canHideLinkPreviews && (message.previewsHidden || message.body.hasLinkPreviews)) {
                item(if (message.previewsHidden) R.string.show_link_previews else R.string.hide_link_previews) {
                    apply(MessageChange.HidePreviews(!message.previewsHidden))
                }
            }
            if (message.unread) item(R.string.mark_read) { show(null); dispatch(Action.Read(message.id)) }
            else item(R.string.mark_unread) { apply(MessageChange.Unread) }
            if (unreadFrom != null) item(R.string.unread_from) { show(null); unreadFrom() }
            val source = permissions?.move
            if (source != null && source.movable(now)) item(R.string.move_messages) {
                show(null)
                dispatch(Action.MoveMessage(source))
            }
            HorizontalDivider(color = palette.outlineVariant)
            item(R.string.source) { inspect(Detail.Source) }
            if (rules.canInspect(message, me.id, Detail.History)) {
                item(if (rules.history == HistoryAccess.Moves) R.string.move_history else R.string.history) { inspect(Detail.History) }
            }
            if (rules.receipts) item(R.string.readers) { inspect(Detail.Readers) }
            if (report != null) item(R.string.report_message) { show(null); report() }
            if (canDelete || access == null) {
                HorizontalDivider(color = palette.outlineVariant)
                if (canDelete) item(R.string.delete_message) { show(MessagePopup.Delete) }
                if (failed) Text(stringResource(R.string.delete_check_failed), Modifier.padding(12.dp), style = type.bodySmall)
                else if (access == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
    }
    if (popup == MessagePopup.Reaction) {
        val mine = message.reactions.filter { it.userId == me.id }.associateBy { it.emoji.key }
        fun react(emoji: Emoji) {
            val existing = mine[emoji.key]
            apply(MessageChange.React(existing?.emoji ?: emoji, existing == null))
        }
        EmojiPicker({ show(null) }, selected = mine.keys, reactByName = { react(Emoji(it)) }) { react(it.emoji) }
    }
    if (popup == MessagePopup.Delete) AlertDialog(onDismissRequest = { show(null) }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.confirm_delete), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(message.sender.displayName(), style = type.titleSmall)
            MessageReview(message)
            if (failed) Text(stringResource(R.string.delete_check_failed))
            else if (access == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else if (!canDelete) ProblemText(Problem.Forbidden)
        } },
        confirmButton = { TextButton({ apply(MessageChange.Delete) }, enabled = canDelete && !busy) { Text(stringResource(R.string.delete_message)) } },
        dismissButton = { TextButton({ show(null) }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun InspectionDialog(view: Inspection, state: Workspace, dispatch: (Action) -> Unit, me: Person) {
    val widget = state.messages.messageById(view.id)?.takeUnless { it.collapsed }?.widget
    if (view.detail == Detail.RenameWidget || view.detail == Detail.AddItem) {
        WidgetEditor(view, widget, me, state, dispatch)
        return
    }
    val title = when (view.detail) {
        Detail.Edit -> R.string.edit_message
        Detail.Source -> R.string.source
        Detail.History -> if (state.messageRules.history == HistoryAccess.Moves) R.string.move_history else R.string.history
        Detail.Quote -> R.string.quote
        Detail.AddItem, Detail.RenameWidget, Detail.Reactions, Detail.Readers, Detail.Voters -> return
    }
    val original = (view.info as? MessageInfo.Source)?.text
    val message = state.messages.messageById(view.id)
    if (view.detail == Detail.Source && original != null) {
        MarkdownSource(view, original, message != null && !message.conversation.mutedDirect(state.mutedUsers),
            message != null && !message.collapsed && message.sender.id !in state.mutedUsers && !message.conversation.mutedDirect(state.mutedUsers), dispatch)
        return
    }
    fun close() { if (state.changing == null) dispatch(Action.CloseInspection) }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (val info = view.info) {
                null -> CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterHorizontally))
                is MessageInfo.Widget, is MessageInfo.History, is MessageInfo.Readers -> Unit
                is MessageInfo.Source -> SelectionContainer { Text(info.text, style = type.bodyMedium, fontFamily = mono) }
            }
            state.problem?.let { ProblemText(it) }
        } },
        confirmButton = { TextButton(::close, enabled = state.changing == null) { Text(stringResource(R.string.close)) } })
}
