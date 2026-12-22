package chat.rill.android.workspace

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.account.LOCAL_WORKSPACES
import chat.rill.android.account.isLocalClient
import chat.rill.android.ui.*
import chat.rill.core.*
import chat.rill.server.OpenCode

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
    var instruction by remember(request?.id, writing.origin) { mutableStateOf("") }
    var change by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    val busy = writing.saving
    val pairing = writing.origin == null || change
    val preview = remember(link) { OpenCode.pairingOrigin(link) }
    LaunchedEffect(connecting, writing) {
        if (connecting && !busy) {
            connecting = false
            if (writing.issue == null) {
                change = false
                link = ""
            }
        }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.write_opencode), style = type.titleLarge) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (pairing) {
                    PairingInput(link, preview, !busy) { link = it; attempted = false }
                } else {
                    val demo = LOCAL_WORKSPACES && isLocalClient(store.client)
                    Text(if (demo) stringResource(R.string.writer_demo) else writing.origin.orEmpty(),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (request == null) {
                        if (!demo) Text(stringResource(R.string.writer_privacy, OpenCode.WRITING_DIRECTORY))
                        Field(instruction, { instruction = it }, stringResource(R.string.writer_prompt), maxLines = 6, enabled = !busy)
                        if (!demo) {
                            TextButton(writer::testConnection, enabled = !busy) { Text(stringResource(R.string.writer_test)) }
                            writing.version?.let { Text(stringResource(R.string.writer_connected, it), style = type.bodyMedium) }
                            FlowRow {
                                TextButton({ change = true }, enabled = !busy) { Text(stringResource(R.string.writer_change)) }
                                TextButton(writer::disconnect, enabled = !busy) { Text(stringResource(R.string.writer_disconnect)) }
                            }
                        }
                    } else {
                        Text(request.label, style = type.titleSmall)
                        if (!here) Text(stringResource(R.string.writer_elsewhere))
                        else {
                            LocalReading {
                                Surface(shape = control, color = palette.surfaceContainerHigh) {
                                    Box(Modifier.padding(12.dp)) {
                                        MarkdownReview(request.instruction, widgets = false, sourceToggle = true)
                                    }
                                }
                                request.result?.let { MarkdownReview(it, sourceToggle = true) }
                            }
                            if (request.result != null) {
                                Text(stringResource(R.string.writer_edit), style = type.bodySmall)
                            } else if (writing.issue == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(stringResource(when {
                                    demo -> R.string.writer_sample
                                    request.queued -> R.string.writer_return
                                    else -> R.string.writer_wait
                                }))
                            }
                        }
                        if (!demo && request.result == null) Text(stringResource(R.string.writer_discard_info), style = type.bodySmall)
                        TextButton({ writer.discard(request); close() }, enabled = !busy) { Text(stringResource(R.string.discard)) }
                    }
                }
                if (busy && request == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                writing.issue?.takeIf {
                    when (it) {
                        WritingIssue.Pair, WritingIssue.PairRejected, WritingIssue.PairNetwork, WritingIssue.PairTls -> pairing && attempted
                        WritingIssue.Test -> !pairing
                        else -> true
                    }
                }?.let { issue ->
                    val message = when (issue) {
                        WritingIssue.Pair -> R.string.writer_pair_error
                        WritingIssue.PairRejected -> R.string.writer_pair_rejected
                        WritingIssue.PairNetwork -> R.string.writer_pair_network
                        WritingIssue.PairTls -> R.string.writer_pair_tls
                        WritingIssue.Connection -> R.string.writer_connection_error
                        WritingIssue.Session -> R.string.writer_session_error
                        WritingIssue.Generation -> R.string.writer_generation_error
                        WritingIssue.Storage -> R.string.writer_storage_error
                        WritingIssue.Test -> R.string.writer_test_error
                    }
                    Text(if (issue == WritingIssue.Session) stringResource(message, OpenCode.WRITING_DIRECTORY)
                        else stringResource(message), color = palette.error)
                }
            }
        }, confirmButton = {
            when {
                pairing -> TextButton({ attempted = true; connecting = true; writer.pair(link) }, enabled = !busy && preview != null) {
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

@Composable
private fun PairingInput(link: String, preview: String?, enabled: Boolean, update: (String) -> Unit) {
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<Int?>(null) }
    val permission = rememberLauncherForActivityResult(RequestPermission()) { allowed ->
        if (allowed) scanning = true else problem = R.string.writer_camera_error
    }
    fun accept(text: String) {
        problem = if (text.isBlank()) R.string.writer_invalid else null
        update(text.trim())
    }
    Text(stringResource(R.string.writer_pair_info))
    FlowRow {
        TextButton({
            problem = null
            when {
                !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA) -> problem = R.string.writer_camera_error
                context.cameraAllowed() -> scanning = true
                else -> permission.launch(Manifest.permission.CAMERA)
            }
        }, enabled = enabled) { Text(stringResource(R.string.writer_scan)) }
        TextButton({
            val clip = context.readClip()?.takeIf { it.itemCount == 1 }?.getItemAt(0)
            accept(clip?.text?.toString().orEmpty())
        }, enabled = enabled) { Text(stringResource(R.string.writer_paste)) }
    }
    Field(link, { problem = null; update(it) }, stringResource(R.string.writer_link), enabled = enabled,
        transformation = PasswordVisualTransformation(), keyboard = KeyboardOptions(keyboardType = KeyboardType.Password))
    if (preview != null) Text(preview, style = type.titleSmall)
    if (problem != null || preview == null && link.isNotBlank()) {
        Text(stringResource(problem ?: R.string.writer_invalid), color = palette.error)
    }
    if (scanning) PairingCamera({ scanning = false }) { scanning = false; accept(it) }
}
