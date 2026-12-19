package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun LocalDraftDialog(store: WorkspaceStore, state: Workspace, demo: Boolean, close: () -> Unit) {
    val drafts by store.localDrafts.collectAsStateWithLifecycle()
    val visible = drafts.filterNot { it.chat.mutedDirect(state.mutedUsers) }
    var deleting by remember(visible) { mutableStateOf<LocalDraft?>(null) }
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
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.discard_draft), style = type.titleLarge) },
            text = { Text(selected.text, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = { TextButton({ deleting = null; store.discardDraft(selected) }) {
                Text(stringResource(R.string.delete), color = palette.error)
            } }, dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.local_drafts), style = type.titleLarge) },
        text = {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                item { Text(stringResource(if (demo) R.string.demo_drafts_hint else R.string.local_drafts_hint),
                    style = type.bodySmall, color = palette.onSurfaceVariant) }
                if (visible.isEmpty()) item { Text(stringResource(R.string.empty), Modifier.padding(top = 16.dp)) }
                items(visible, key = { it.key }) { draft ->
                    val chat = draft.chat
                    val destination = if (chat is Conversation.Thread) state.subscriptions[chat.channel.id]?.let {
                        chat.copy(channel = it.channel)
                    } ?: chat else chat
                    Column(Modifier.fillMaxWidth().padding(top = 16.dp)) {
                        Text(destinationLabel(destination), style = type.titleSmall)
                        if (draft.parked != null) Text(stringResource(R.string.parked_draft), style = type.bodySmall, color = palette.onSurfaceVariant)
                        if (draft.unconfirmedSchedule != null) Text(stringResource(R.string.check_schedule), style = type.bodySmall, color = palette.error)
                        Text(draft.text, style = type.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
                        draft.problem?.let { ProblemText(it) }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            TextButton({
                                if (draft.unconfirmedSchedule != null) reviewing = draft
                                else { close(); store.openDraft(draft) }
                            }, enabled = drafts.none { it.sending && it.chat.key == chat.key }) {
                                Text(stringResource(R.string.open_draft))
                            }
                            Spacer(Modifier.weight(1f))
                            if (draft.sending) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                            else Tool(R.drawable.ms_close, stringResource(R.string.delete)) { deleting = draft }
                        }
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                }
            }
        }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
