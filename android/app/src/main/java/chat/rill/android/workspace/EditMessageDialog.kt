package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun EditMessageDialog(view: Inspection, state: Workspace, store: WorkspaceStore, preferences: PreferenceState) {
    val source = view.info as? MessageInfo.Source ?: return
    val text = view.edit?.text ?: return
    val message = state.messages.find { it.id == view.id }
    val target = message?.let { state.editTarget(store.client.me.id, policyTime(state.messageRules, it.timestamp)) }
    val busy = state.changing != null
    val changed = source.text != text
    val count = remember(text) { text.messageLength() }
    val canSave = target != null && !busy && changed && count in 1..preferences.messageLimit
    var discard by remember(view.id) { mutableStateOf(false) }
    fun close() {
        if (busy) return
        if (changed) discard = true else store.dispatch(Action.CloseInspection)
    }
    fun save() {
        if (canSave) store.dispatch(Action.ChangeMessage(view.id, MessageChange.Edit(source.text, text)))
    }
    AlertDialog(onDismissRequest = ::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.edit_message), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (target != null) {
                Text(destinationLabel(target.conversation), style = type.titleSmall)
                MessageCounter(count, preferences.messageLimit)
                MessageInput(state, store, preferences, target.conversation, canSave, view, ::save)
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                else TextButton({ store.editTools.preview(text, editing = true) }, enabled = text.isNotBlank()) {
                    Text(stringResource(R.string.preview_message))
                }
            } else {
                Text(stringResource(R.string.edit_expired), style = type.bodySmall, color = palette.error)
                SelectionContainer { Text(text, style = type.bodyMedium) }
            }
            state.problem?.let { ProblemText(it) }
        } }, confirmButton = { TextButton(::save, enabled = canSave) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(::close, enabled = !busy) { Text(stringResource(R.string.close)) } })
    if (discard) AlertDialog(onDismissRequest = { discard = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.discard_edits), style = type.titleLarge) },
        confirmButton = { TextButton({ store.dispatch(Action.CloseInspection) }) { Text(stringResource(R.string.discard), color = palette.error) } },
        dismissButton = { TextButton({ discard = false }) { Text(stringResource(R.string.keep_editing)) } })
}
