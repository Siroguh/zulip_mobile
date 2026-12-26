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

@Composable
internal fun EditMessageDialog(view: Inspection, state: Workspace, store: WorkspaceStore, preferences: PreferenceState) {
    val source = view.info as? MessageInfo.Source ?: return
    val text = view.edit?.text ?: return
    val message = state.messages.messageById(view.id)
    val target = message?.let { state.editTarget(store.client.me.id, policyTime(state.messageRules, it.timestamp)) }
    val busy = state.changing != null
    val changed = source.text != text
    val count = remember(text) { text.messageLength() }
    val canSave = target != null && !busy && changed && count <= preferences.messageLimit
    var discard by remember(view.id) { mutableStateOf(false) }
    var clear by remember(view.id) { mutableStateOf<Inspection?>(null) }
    fun close() {
        if (busy) return
        if (changed) discard = true else store.dispatch(Action.CloseInspection)
    }
    fun save() {
        if (!canSave) return
        if (count == 0) clear = view
        else store.dispatch(Action.ChangeMessage(view.id, MessageChange.Edit(source.text, text)))
    }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.edit_message), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().fileDrop(store, state.visit, target != null && !busy && state.uploadLimitMiB != 0,
            edit = view.id).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (target != null) {
                Text(destinationLabel(target.conversation), style = type.titleSmall)
                MessageCounter(count, preferences.messageLimit)
                MessageInput(state, store, preferences, target.conversation, canSave, view, ::save)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (count == 0) Text(stringResource(R.string.clear_content_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                else TextButton({ store.editTools.preview(text, editing = true, destination = target.conversation) }) {
                    Text(stringResource(R.string.preview_message))
                }
            } else {
                Text(stringResource(R.string.edit_expired), style = type.bodySmall, color = palette.error)
                MarkdownReview(text, sourceToggle = true, destination = message?.conversation,
                    images = message?.let(state::canPreviewLinkedMedia) == true)
            }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton(::save, enabled = canSave) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(::close, enabled = !busy) { Text(stringResource(R.string.close)) } })
    clear?.takeIf { it === view && canSave }?.let { review ->
        AlertDialog(onDismissRequest = { clear = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.confirm_clear_content), style = type.titleLarge) },
            text = { Text(stringResource(R.string.clear_content_note)) },
            confirmButton = { TextButton({ clear = null; store.dispatch(Action.ClearContent(review)) }) {
                Text(stringResource(R.string.clear_content), color = palette.error)
            } },
            dismissButton = { TextButton({ clear = null }) { Text(stringResource(R.string.keep_editing)) } })
    }
    if (discard) AlertDialog(onDismissRequest = { discard = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.discard_edits), style = type.titleLarge) },
        confirmButton = { TextButton({ store.dispatch(Action.CloseInspection) }) { Text(stringResource(R.string.discard), color = palette.error) } },
        dismissButton = { TextButton({ discard = false }) { Text(stringResource(R.string.keep_editing)) } })
}
