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
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

private val quickEmoji = listOf(
    Emoji("+1", "1f44d"), Emoji("heart", "2764"), Emoji("tada", "1f389"),
    Emoji("joy", "1f602"), Emoji("eyes", "1f440"), Emoji("check", "2705"),
)

@Composable
internal fun Reactions(message: Message, me: Person, busy: Boolean, dispatch: (Action) -> Unit) {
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
                    Text(votes.size.toString(), style = type.bodyMedium)
                }
            }
        }
    }
}

private enum class Popup { Menu, Reaction, Custom, Delete }

@Composable
internal fun MessageMenu(message: Message, me: Person, inFeed: Boolean, busy: Boolean, dispatch: (Action) -> Unit, report: (() -> Unit)?,
                         canHideLinkPreviews: Boolean) {
    var popup by remember(message.id) { mutableStateOf<Popup?>(null) }
    val links = LocalConversationLinks.current
    val copy = rememberCopyLink()
    fun apply(change: MessageChange) {
        popup = null
        dispatch(Action.ChangeMessage(message.id, change))
    }
    fun inspect(detail: Detail) {
        popup = null
        dispatch(Action.Inspect(message.id, detail))
    }
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.actions_for, message.sender.name)) { popup = Popup.Menu }
        DropdownMenu(expanded = popup == Popup.Menu, onDismissRequest = { popup = null },
            shape = MaterialTheme.shapes.large, containerColor = palette.surface) {
            @Composable fun item(label: Int, click: () -> Unit) {
                DropdownMenuItem(text = { Text(stringResource(label), style = type.bodyLarge,
                    color = if (label == R.string.delete_message) palette.error else palette.onSurface) },
                    enabled = !busy, onClick = click)
            }
            Text(LocalClock.current.exact(message.timestamp), Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                style = type.labelMedium, color = palette.onSurfaceVariant)
            HorizontalDivider(color = palette.outlineVariant)
            item(R.string.react) { popup = Popup.Reaction }
            item(if (message.starred) R.string.unstar else R.string.star) { apply(MessageChange.Star(!message.starred)) }
            if (inFeed) item(R.string.open_link) { popup = null; dispatch(Action.Open(message.conversation, message.id)) }
            else item(R.string.quote) { inspect(Detail.Quote) }
            item(R.string.copy_message_link) { popup = null; copy(links.url(message)) }
            item(R.string.view_profile) { popup = null; dispatch(Action.ViewProfile(message.sender)) }
            item(R.string.remind_me) { popup = null; dispatch(Action.Remind(message.id)) }
            item(if (message.collapsed) R.string.expand_message else R.string.collapse_message) {
                apply(MessageChange.Collapse(!message.collapsed))
            }
            if (canHideLinkPreviews && (message.previewsHidden || message.body.hasLinkPreviews)) {
                item(if (message.previewsHidden) R.string.show_link_previews else R.string.hide_link_previews) {
                    apply(MessageChange.HidePreviews(!message.previewsHidden))
                }
            }
            if (message.unread) item(R.string.mark_read) { popup = null; dispatch(Action.Read(message.id)) }
            else item(R.string.mark_unread) { apply(MessageChange.Unread) }
            if (!inFeed) item(R.string.unread_from) { popup = null; dispatch(Action.MarkRange(false, message.id)) }
            if (!inFeed && message.conversation is Conversation.Thread) item(R.string.move_messages) {
                popup = null
                dispatch(Action.StartMove(message.id, MoveRange.One))
            }
            HorizontalDivider(color = palette.outlineVariant)
            item(R.string.source) { inspect(Detail.Source) }
            item(R.string.history) { inspect(Detail.History) }
            item(R.string.readers) { inspect(Detail.Readers) }
            if (report != null) item(R.string.report_message) { popup = null; report() }
            if (message.sender.id == me.id) {
                HorizontalDivider(color = palette.outlineVariant)
                if (!inFeed && message.widget == null) item(R.string.edit_message) { inspect(Detail.Edit) }
                item(R.string.delete_message) { popup = Popup.Delete }
            }
        }
    }
    if (popup == Popup.Custom || popup == Popup.Reaction) {
        var name by remember { mutableStateOf("") }
        fun react(emoji: Emoji) {
            val mine = message.reactions.any { it.userId == me.id && it.emoji.key == emoji.key }
            apply(MessageChange.React(emoji, !mine))
        }
        if (popup == Popup.Custom) {
            EmojiPicker({ popup = Popup.Reaction }, ::react)
            return
        }
        AlertDialog(onDismissRequest = { popup = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.react), style = type.titleLarge) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.Center, modifier = Modifier.fillMaxWidth()) {
                    quickEmoji.forEach { emoji ->
                        IconButton({ react(emoji) }, Modifier.semantics { contentDescription = emoji.name }) {
                            Text(emoji.label, style = type.headlineLarge)
                        }
                    }
                }
                Field(name, { name = it }, stringResource(R.string.emoji_name))
                if (LocalEmoji.current.active.isNotEmpty()) TextButton({ popup = Popup.Custom }) {
                    Text(stringResource(R.string.custom_emoji))
                }
            } },
            confirmButton = {
                val value = name.trim().trim(':')
                val custom = LocalEmoji.current.names[value.lowercase()]
                TextButton({ react(custom?.emoji ?: Emoji(value)) }, enabled = value.isNotBlank()) {
                    Text(stringResource(R.string.react))
                }
            }, dismissButton = { TextButton({ popup = null }) { Text(stringResource(R.string.cancel)) } })
    }
    if (popup == Popup.Delete) AlertDialog(onDismissRequest = { popup = null }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.confirm_delete), style = type.titleLarge) },
        text = { Text(message.preview, style = type.bodyMedium, maxLines = 5) },
        confirmButton = { TextButton({ apply(MessageChange.Delete) }) { Text(stringResource(R.string.delete_message), color = palette.error) } },
        dismissButton = { TextButton({ popup = null }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun InspectionDialog(view: Inspection, state: Workspace, dispatch: (Action) -> Unit, calls: CallLinks, me: Person) {
    val widget = state.messages.find { it.id == view.id && !it.collapsed }?.widget
    if (view.detail == Detail.RenameWidget || view.detail == Detail.AddItem) {
        WidgetEditor(view, widget, me, state, dispatch)
        return
    }
    val title = when (view.detail) {
        Detail.Edit -> R.string.edit_message
        Detail.Source -> R.string.source
        Detail.History -> R.string.history
        Detail.Readers -> R.string.readers
        Detail.Quote -> R.string.quote
        Detail.Voters -> R.string.voters
        Detail.AddItem, Detail.RenameWidget -> return
    }
    val original = (view.info as? MessageInfo.Source)?.text
    var edit by remember(view.id, original) { mutableStateOf(original.orEmpty()) }
    fun close() { if (state.changing == null) dispatch(Action.CloseInspection) }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (val info = view.info) {
                null -> CircularProgressIndicator(Modifier.size(24.dp).align(Alignment.CenterHorizontally))
                is MessageInfo.Widget -> Unit
                is MessageInfo.Source -> if (view.detail == Detail.Edit) {
                    Field(edit, { edit = it; dispatch(Action.Typing(view.id)) }, stringResource(R.string.message),
                        maxLines = 9, enabled = state.changing == null)
                    val options by calls.options.collectAsStateWithLifecycle()
                    if (options != null) TextButton({ calls.open((state.screen as Screen.Thread).chat, view.id) },
                        enabled = state.changing == null) { Text(stringResource(R.string.add_call)) }
                    CallDialog(calls, view.id) { label, url ->
                        edit = Selection(edit, edit.length).insertCall(label, url).text
                        dispatch(Action.Typing(view.id))
                    }
                } else SelectionContainer { Text(info.text, style = type.bodyMedium, fontFamily = mono) }
                is MessageInfo.Readers -> {
                    val people = if (view.detail == Detail.Voters) {
                        val option = widget?.items?.find { it.key == view.item }
                        if (option != null) Text(option.label, style = type.titleMedium)
                        val directory = info.people.associateBy { it.id }
                        option?.voters.orEmpty().map { directory[it] ?: Person(it, "#$it") }
                    } else info.people
                    val visible = people.filterNot { it.id in state.mutedUsers }
                    if (visible.isEmpty()) Text(stringResource(if (view.detail == Detail.Voters) R.string.no_voters else R.string.no_receipts))
                    visible.forEach { Text(it.name, style = type.bodyLarge) }
                }
                is MessageInfo.History -> info.revisions.forEach { version ->
                    Text(listOfNotNull(timeLabel(version.timestamp, true), version.author?.let { "#$it" },
                        if ((state.screen as? Screen.Thread)?.chat is Conversation.Thread) version.topic.ifEmpty { LocalEmptyTopic.current }
                        else null).joinToString(" · "), style = type.labelSmall)
                    SelectionContainer { Text(version.source, style = type.bodyMedium) }
                    HorizontalDivider(color = palette.outlineVariant)
                }
            }
            state.problem?.let { ProblemText(it) }
        } },
        confirmButton = {
            if (view.detail == Detail.Edit && original != null) {
                TextButton({ dispatch(Action.ChangeMessage(view.id, MessageChange.Edit(original, edit))) },
                    enabled = state.changing == null && edit.isNotBlank() && edit != original) { Text(stringResource(R.string.save)) }
            }
        }, dismissButton = { TextButton(::close, enabled = state.changing == null) { Text(stringResource(R.string.close)) } })
}
