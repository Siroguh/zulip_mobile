package chat.zurill.android.workspace

import android.view.KeyEvent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun LocalDraftDialog(store: WorkspaceStore, state: Workspace, demo: Boolean, close: () -> Unit) {
    val drafts by store.localDrafts.collectAsStateWithLifecycle()
    val here = (state.screen as? Screen.Thread)?.chat?.key
    val visible = remember(drafts, state.mutedUsers, here) {
        drafts.filterNot { it.chat.mutedDirect(state.mutedUsers) }.sortedBy { it.chat.key != here }
    }
    val available = visible.filterNot { it.sending }
    val sending = visible.filter { it.sending }.mapTo(mutableSetOf()) { it.chat.key }
    var selection by remember(visible) { mutableStateOf<Set<String>?>(null) }
    var deleting by remember(visible) { mutableStateOf<List<LocalDraft>?>(null) }
    var reviewing by remember(visible) { mutableStateOf<LocalDraft?>(null) }
    val review = reviewing
    if (review != null) {
        AlertDialog(onDismissRequest = { reviewing = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.check_schedule), style = type.titleLarge) },
            text = { Text(stringResource(R.string.schedule_copy_warning)) },
            confirmButton = { TextButton({ close(); store.openDraft(review, reviewed = true) }) { Text(stringResource(R.string.open_draft)) } },
            dismissButton = { TextButton({ reviewing = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val pending = deleting
    if (pending != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(if (pending.size == 1) stringResource(R.string.discard_draft)
                else stringResource(R.string.discard_drafts, pending.size), style = type.titleLarge) },
            text = { LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(pending, key = { it.key }) { DraftSummary(it, state, review = true) }
            } },
            confirmButton = { TextButton({ deleting = null; store.discardDrafts(pending) }) {
                Text(stringResource(R.string.delete), color = palette.error)
            } }, dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val selected = selection
    val pins = if (selected == null) LocalViewPins.current?.forList(BuiltInView.Drafts, {
        store.state.value.browsingDrafts && selection == null && reviewing == null && deleting == null
    }, close) else null
    fun cancel() { if (selected != null) selection = null else close() }
    AlertDialog(onDismissRequest = ::cancel, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.local_drafts), Modifier.weight(1f), style = type.titleLarge)
            if (pins != null) ListPinButton(pins, store, state)
        } },
        text = {
            Column(Modifier.fillMaxWidth()) {
                if (pins != null) {
                    ViewPinProblem(pins)
                    ViewPinShortcuts(pins)
                }
                if (selected == null) Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.demo_drafts_hint else R.string.local_drafts_hint),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
                else Option(selected.size == available.size, R.string.select_all_drafts, true) { all ->
                    selection = if (all) available.mapTo(mutableSetOf()) { it.key } else emptySet()
                }
                LazyColumn(Modifier.heightIn(max = 440.dp)) {
                    if (visible.isEmpty()) item { Text(stringResource(R.string.empty), Modifier.padding(top = 16.dp)) }
                    items(visible, key = { it.key }) { draft ->
                        DraftRow(draft, state, selected?.contains(draft.key), draft.chat.key !in sending,
                            toggle = { if (selected != null) selection = if (it) selected + draft.key else selected - draft.key },
                            open = {
                                if (draft.unconfirmedSchedule != null) reviewing = draft
                                else { close(); store.openDraft(draft) }
                            }, delete = { deleting = listOf(draft) })
                        HorizontalDivider(color = palette.outlineVariant)
                    }
                }
            }
        }, confirmButton = {
            if (selected == null) TextButton(close) { Text(stringResource(R.string.close)) }
            else TextButton({ deleting = available.filter { it.key in selected } }, enabled = selected.isNotEmpty(),
                colors = ButtonDefaults.textButtonColors(contentColor = palette.error)) {
                Text(stringResource(R.string.delete_selected_drafts, selected.size))
            }
        }, dismissButton = {
            if (selected != null) TextButton(::cancel) { Text(stringResource(R.string.cancel)) }
            else if (available.isNotEmpty()) TextButton({ selection = emptySet() }) { Text(stringResource(R.string.select_drafts)) }
        })
}

@Composable
private fun DraftRow(draft: LocalDraft, state: Workspace, selected: Boolean?, canOpen: Boolean,
                     toggle: (Boolean) -> Unit, open: () -> Unit, delete: () -> Unit) {
    val action = if (selected != null) Modifier.toggleable(selected, !draft.sending, Role.Checkbox, onValueChange = toggle)
    else Modifier.onPreviewKeyEvent { event ->
        val key = event.nativeKeyEvent
        if (draft.sending || key.deviceId < 0 || !key.hasNoModifiers() || key.keyCode != KeyEvent.KEYCODE_DEL) false
        else {
            if (key.action == KeyEvent.ACTION_DOWN && key.repeatCount == 0) delete()
            true
        }
    }.clickable(enabled = canOpen, onClickLabel = stringResource(R.string.open_draft), onClick = open)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).then(action).heightIn(min = 48.dp).padding(vertical = 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { DraftSummary(draft, state, opening = selected == null) }
                if (selected != null) Checkbox(selected, null, enabled = !draft.sending)
            }
            if (selected == null && canOpen) Text(stringResource(R.string.open_draft), Modifier.padding(top = 8.dp),
                style = type.labelLarge, color = palette.primary)
        }
        if (draft.text.isNotBlank()) PreviewAction(draft) {
            Text(destinationLabel(draft.chat), style = type.titleSmall)
            MarkdownReview(draft.text, destination = draft.chat, sourceToggle = true)
        }
        if (draft.sending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        else if (selected == null) Tool(R.drawable.ms_close, stringResource(R.string.delete), delete)
    }
}

@Composable
private fun DraftSummary(draft: LocalDraft, state: Workspace, opening: Boolean = false, review: Boolean = false) {
    val chat = draft.chat
    val destination = if (chat is Conversation.Thread) state.subscriptions[chat.channel.id]?.let {
        chat.copy(channel = it.channel)
    } ?: chat else chat
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(destinationLabel(destination), style = type.titleSmall)
        MarkdownReview(draft.text, lines = if (review) null else 4, destination = draft.chat)
        if (draft.parked != null) Text(stringResource(if (opening) R.string.parked_draft else R.string.separate_draft),
            style = type.bodySmall, color = palette.onSurfaceVariant)
        if (draft.unconfirmedSchedule != null) Text(stringResource(R.string.check_schedule), style = type.bodySmall, color = palette.error)
        draft.problem?.let { ProblemText(it) }
    }
}
