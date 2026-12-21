package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun WriterPanel(store: WorkspaceStore, state: Workspace, chat: Conversation, expanded: Boolean,
                         open: () -> Unit, close: () -> Unit) {
    val writer = store.writer ?: return
    val writing by writer.state.collectAsStateWithLifecycle()
    val request = writing.request
    val here = request?.destination == chat.key
    val status = when {
        writing.issue != null -> R.string.writer_attention
        request?.result != null -> R.string.writer_review
        request?.queued == true -> R.string.writer_queued
        else -> R.string.writer_starting
    }
    if (here) TextButton(open, Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
        Text(stringResource(status), Modifier.fillMaxWidth(), style = type.labelLarge)
    }
    if (!expanded) return

    // Neither field participates in saved instance state or the Zulip draft lifecycle.
    var link by remember(writing.origin) { mutableStateOf("") }
    var instruction by remember(request?.id) { mutableStateOf("") }
    val busy = writing.saving
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.write_opencode), style = type.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (writing.origin == null) {
                    Text(stringResource(R.string.writer_pair_info))
                    Field(link, { link = it }, stringResource(R.string.writer_link), enabled = !busy,
                        transformation = PasswordVisualTransformation(), keyboard = KeyboardOptions(keyboardType = KeyboardType.Password))
                } else {
                    Text(if (writer.demo) stringResource(R.string.writer_demo) else writing.origin.orEmpty(),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (request == null) {
                        if (!writer.demo) Text(stringResource(R.string.writer_privacy))
                        Field(instruction, { instruction = it }, stringResource(R.string.writer_prompt), maxLines = 6, enabled = !busy)
                        if (!writer.demo) TextButton(writer::disconnect, enabled = !busy) { Text(stringResource(R.string.writer_disconnect)) }
                    } else {
                        Text(request.label, style = type.titleSmall)
                        if (!here) Text(stringResource(R.string.writer_elsewhere))
                        else {
                            Text(request.instruction, style = type.bodyMedium, color = palette.onSurfaceVariant)
                            val result = request.result
                            if (result != null) {
                                HorizontalDivider(color = palette.outlineVariant)
                                Text(result, style = type.bodyLarge)
                                Text(stringResource(R.string.writer_edit), style = type.bodySmall)
                            } else if (writing.issue == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(stringResource(when {
                                    writer.demo -> R.string.writer_sample
                                    request.queued -> R.string.writer_return
                                    else -> R.string.writer_wait
                                }))
                            }
                        }
                        if (!writer.demo && request.result == null) Text(stringResource(R.string.writer_discard_info), style = type.bodySmall)
                        TextButton({ writer.discard(request); close() }, enabled = !busy) { Text(stringResource(R.string.discard)) }
                    }
                }
                writing.issue?.let { issue ->
                    Text(stringResource(when (issue) {
                        WritingIssue.Pair -> R.string.writer_pair_error
                        WritingIssue.Connection -> R.string.writer_connection_error
                        WritingIssue.Generation -> R.string.writer_generation_error
                        WritingIssue.Storage -> R.string.writer_storage_error
                    }), color = palette.error)
                }
            }
        }, confirmButton = {
            when {
                writing.origin == null -> TextButton({ writer.pair(link) }, enabled = !busy && link.isNotBlank()) {
                    Text(stringResource(R.string.writer_pair))
                }
                request == null -> TextButton({ writer.compose(chat, instruction) }, enabled = !busy && instruction.isNotBlank()) {
                    Text(stringResource(R.string.writer_generate))
                }
                here && request.result != null -> TextButton({ if (store.insertAnswer(request, state.visit)) close() }, enabled = !busy && !state.sending) {
                    Text(stringResource(if (state.draft.isEmpty()) R.string.insert else R.string.writer_append))
                }
                here && writing.issue != null -> TextButton(writer::retry, enabled = !busy) { Text(stringResource(R.string.retry)) }
                else -> Unit
            }
        }, dismissButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
