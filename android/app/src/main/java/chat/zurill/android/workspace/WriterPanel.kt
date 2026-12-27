package chat.zurill.android.workspace

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.account.isLocalClient
import chat.zurill.android.ui.*
import chat.zurill.core.*
import chat.zurill.server.OpenCode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun WriterPanel(store: WorkspaceStore, state: Workspace, chat: Conversation, expanded: Boolean,
                         open: () -> Unit, close: () -> Unit) {
    val writer = store.writer ?: return
    val writing by writer.state.collectAsStateWithLifecycle()
    val request = writing.request
    val here = request?.destination == chat.key
    if (here) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
        when {
            writing.needsWorkspace || writing.issue != null -> WriterAction(R.drawable.ms_refresh, R.string.writer_attention, click = open)
            request?.result != null -> WriterAction(R.drawable.ms_visibility, R.string.writer_review, click = open)
            else -> WriterAction(R.drawable.ms_edit_square,
                if (request?.queued == true) R.string.writer_queued else R.string.writer_starting, click = open)
        }
    }
    if (!expanded) return

    // Keep writer inputs out of saved instance state and the Zulip draft lifecycle.
    var link by remember(writing.origin) { mutableStateOf("") }
    var instruction by remember(request?.id, writing.origin) { mutableStateOf("") }
    var pairing by remember { mutableStateOf(false) }
    var deleting by remember(writing.origin) { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var attempted by remember { mutableStateOf(false) }
    val origin = writing.origin
    val files = remember(origin, request, pairing) { WriterFiles() }
    DisposableEffect(files) { onDispose { files.finish() } }
    val busy = writing.saving || files.busy
    val writable = !state.sending && store.canAttachUpload(null)
    val canAttach = writable && state.uploadLimitMiB != 0
    // Picker results can arrive before Compose has observed navigation or a different request.
    fun current(): Boolean {
        val live = store.state.value
        val active = writer.state.value
        return live.visit == state.visit && (live.screen as? Screen.Thread)?.chat?.key == chat.key &&
            live.inspection == null && active.request === request && active.origin == origin && !active.saving
    }
    fun canGenerate() = current() && store.canAttachUpload(null)
    val images = LocalReviewImages.current && state.canPreviewUploads(chat)
    val host = store.client.uploadHost
    val demo = LOCAL_WORKSPACES && isLocalClient(store.client)
    val preview = remember(link) { OpenCode.pairingOrigin(link) }
    LaunchedEffect(connecting, writing) {
        if (connecting && !busy) {
            connecting = false
            if (writing.issue == null) {
                pairing = false
                link = ""
            }
        }
    }
    Dialog(onDismissRequest = close) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = palette.surface) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.writer_title), Modifier.heightIn(min = 48.dp).wrapContentHeight()
                        .semantics { heading() }, style = type.titleLarge)
                    Row {
                        if (!demo && !pairing && request == null) {
                            if (writing.origin == null) {
                                WriterAction(R.drawable.ms_add, R.string.writer_add, !busy) { pairing = true }
                            } else {
                                if (!writing.needsWorkspace) WriterAction(R.drawable.ms_network_check, R.string.writer_test, !busy, click = writer::testConnection)
                                WriterAction(R.drawable.ms_edit_square, R.string.writer_change, !busy) { pairing = true }
                                WriterAction(R.drawable.ms_delete, R.string.writer_delete, !busy) { deleting = true }
                            }
                        }
                        WriterAction(R.drawable.ms_close, R.string.close, click = close)
                    }
                }
                val scroll = rememberScrollState()
                LaunchedEffect(request?.id, pairing, writing.needsWorkspace) { scroll.scrollTo(0) }
                Column(Modifier.weight(1f, fill = false).verticalScroll(scroll),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (pairing) {
                        PairingInput(link, preview, !busy, update = { link = it; attempted = false }) { workspace ->
                            attempted = true
                            connecting = true
                            writer.pair(link, workspace)
                        }
                    } else if (writing.needsWorkspace) {
                        Text(stringResource(R.string.writer_verify, origin.orEmpty()), style = type.titleSmall)
                        Text(stringResource(R.string.writer_upgrade), style = type.bodyMedium)
                        if (request != null) {
                            Text(request.label, style = type.titleSmall)
                            if (!here) Text(stringResource(R.string.writer_elsewhere))
                        }
                        val resume = request != null && request.result == null
                        if (resume) Text(stringResource(R.string.writer_resume_notice), style = type.bodyMedium)
                        WorkspaceInput(!busy) { workspace ->
                            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                                WriterAction(R.drawable.ms_check, if (resume) R.string.writer_resume else R.string.writer_save_workspace,
                                    !busy && workspace != null, primary = true) { workspace?.let(writer::setWorkspace) }
                            }
                        }
                    } else if (request == null) {
                        if (!demo) writing.origin?.let { Text(it, style = type.bodySmall, color = palette.onSurfaceVariant) }
                        val ready = !busy && writing.origin != null && writable
                        Field(instruction, { instruction = it }, stringResource(R.string.writer_prompt),
                            Modifier.fillMaxWidth(), maxLines = 6, enabled = ready)
                        if (images && instruction.mayContainUpload()) key(store, writing.origin, chat.key) {
                            WriterReview(instruction, host, images, input = true)
                        }
                        WriterInputs(files.inputs, remove = { file ->
                            files.inputs = files.inputs - file
                            files.notice = null
                        }, enabled = !busy)
                        if (writing.origin != null) {
                            Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.writer_demo_flow else R.string.writer_flow),
                                style = type.bodySmall, color = palette.onSurfaceVariant)
                            Text(stringResource(R.string.writer_limits, WRITING_FILE_LIMIT, WRITING_BYTE_LIMIT / 1048576),
                                style = type.bodySmall, color = palette.onSurfaceVariant)
                            if (!writable) Text(stringResource(R.string.writer_unavailable), style = type.bodySmall, color = palette.error)
                        }
                        Row(Modifier.fillMaxWidth()) {
                            key(files) { WriterPickers(files, ready, ::current) }
                            Spacer(Modifier.weight(1f))
                            WriterAction(R.drawable.ms_send, R.string.writer_generate,
                                ready && (instruction.isNotBlank() || files.inputs.isNotEmpty()), primary = true) {
                                if (!files.busy && canGenerate()) writer.compose(chat, instruction, files.inputs)
                            }
                        }
                        writing.version?.let { Text(stringResource(R.string.writer_connected, it), style = type.bodyMedium) }
                    } else {
                        Text(request.label, style = type.titleSmall)
                        if (!here) Text(stringResource(R.string.writer_elsewhere))
                        else {
                            key(store, request.id) {
                                if (request.instruction.isNotBlank()) Surface(shape = control, color = palette.surfaceContainerHigh) {
                                    Box(Modifier.padding(12.dp)) {
                                        WriterReview(request.instruction, host, images)
                                    }
                                }
                                WriterInputs(request.inputs)
                                request.result?.let { text ->
                                    if (text.isNotBlank()) WriterReview(text, host, images, answer = true)
                                    if (request.omitted) Text(stringResource(R.string.writer_omitted),
                                        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodySmall, color = palette.error)
                                    key(files) { WriterOutputs(request.outputs, files, !busy, canAttach, ::current) }
                                }
                            }
                            if (request.result == null && writing.issue == null) {
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                Text(stringResource(if (request.queued) R.string.writer_queued else R.string.writer_starting))
                            }
                        }
                    }
                    if (busy && request == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                    writing.issue?.takeIf {
                        when (it) {
                            WritingIssue.Pair, WritingIssue.PairRejected, WritingIssue.PairNetwork, WritingIssue.PairTls -> pairing && attempted
                            WritingIssue.Test -> !pairing
                            else -> true
                        }
                    }?.let { WriterError(it) }
                }
                if (files.busy && request != null) LinearProgressIndicator(Modifier.fillMaxWidth())
                files.notice?.let { notice ->
                    Text(stringResource(notice), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                        style = type.bodySmall, color = if (notice == R.string.file_saved) palette.onSurfaceVariant else palette.error)
                }
                if (request != null) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    WriterAction(R.drawable.ms_delete, R.string.discard, !busy) { writer.discard(request); close() }
                    if (!writing.needsWorkspace && here && request.result != null) {
                        if (request.outputs.isNotEmpty()) {
                            WriterAction(R.drawable.ms_attach_file, R.string.writer_stage,
                                !busy && canAttach && files.selected.isNotEmpty(), primary = files.selected.isNotEmpty()) {
                                val chosen = request.outputs.filter { it in files.selected }
                                if (store.attachWriterFiles(request, state.visit, chosen)) close()
                                else files.notice = R.string.writer_upload_unavailable
                            }
                        }
                        WriterInsert(request, state.draft.isEmpty(), !busy && writable, files.selected.isEmpty()) {
                            if (store.insertAnswer(request, state.visit)) close()
                            else files.notice = R.string.writer_unavailable
                        }
                    } else if (!writing.needsWorkspace && here && writing.issue != null) {
                        WriterAction(R.drawable.ms_refresh, R.string.retry, !busy && writable) { if (canGenerate()) writer.retry() }
                    }
                }
            }
        }
    }
    if (deleting) AlertDialog(onDismissRequest = { deleting = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.writer_confirm_delete), style = type.titleLarge) },
        text = { Text(writing.origin.orEmpty()) },
        confirmButton = { WriterAction(R.drawable.ms_delete, R.string.writer_delete, !busy) {
            deleting = false
            writer.disconnect()
        } },
        dismissButton = { WriterAction(R.drawable.ms_close, R.string.cancel) { deleting = false } })
}

@Composable
private fun WriterInsert(request: WritingRequest, empty: Boolean, enabled: Boolean, primary: Boolean, insert: () -> Unit) {
    if (request.result.isNullOrBlank()) return
    val icon = if (empty) R.drawable.ms_check else R.drawable.ms_add
    val title = if (empty) R.string.insert else R.string.writer_append
    var confirm by remember(request) { mutableStateOf(false) }
    WriterAction(icon, title, enabled, primary) {
        if (request.outputs.isEmpty()) insert() else confirm = true
    }
    if (confirm) AlertDialog(onDismissRequest = { confirm = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.writer_text_only), style = type.titleLarge) },
        text = { Text(stringResource(R.string.writer_text_warning)) },
        confirmButton = { WriterAction(icon, title, enabled) { confirm = false; insert() } },
        dismissButton = { WriterAction(R.drawable.ms_close, R.string.cancel) { confirm = false } })
}

private class WriterPreview(val body: MessageBody, val widget: MessageWidget?, val uploads: List<Attachment>)

/** Keep generated Markdown, mentions, links and code inside the offline reader.
 * Only a separate, user-selected canonical upload can reach workspace downloads. */
@Composable
private fun WriterReview(text: String, host: String, images: Boolean, input: Boolean = false, answer: Boolean = false) {
    key(text, host) {
        var source by remember { mutableStateOf(false) }
        Column(Modifier.fillMaxWidth()) {
            if (source) SelectionContainer { Text(text, style = messageType.bodyMedium, fontFamily = mono) }
            else {
                val preview by produceState<WriterPreview?>(null) {
                    value = withContext(Dispatchers.Default) {
                        val body = MessageBody(localMarkdown(text, imagePreviews = false))
                        val widget = if (answer) widgetCommand(text) else null
                        WriterPreview(body, widget, if (widget == null) body.reviewUploadChoices(host) else emptyList())
                    }
                }
                preview?.let { ready ->
                    if (!input) LocalReading {
                        when {
                            ready.widget != null -> WidgetCard(ready.widget)
                            ready.body.blocks.isEmpty() -> Text(text, style = messageType.bodyMedium)
                            else -> SelectionContainer { MessageText(ready.body, "") }
                        }
                    }
                    if (images) for (file in ready.uploads) key(file) {
                        var load by remember { mutableStateOf(false) }
                        if (load) UploadPreview(file, InlineImage(file.url, "", null), host, fallback = true)
                        else TextButton({ load = true }) {
                            val name = file.name.filterNot { it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }
                            Text(stringResource(R.string.writer_load_image, name, host))
                        }
                    }
                }
            }
            if (!input) writerSourceAction(source) { source = !source }
        }
    }
}

@Composable
private fun WriterError(issue: WritingIssue) {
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
    Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = palette.error)
}

private val writerSourceAction: @Composable (Boolean, () -> Unit) -> Unit = { source, toggle ->
    WriterAction(if (source) R.drawable.ms_visibility else R.drawable.ms_code,
        if (source) R.string.hide_source else R.string.source, click = toggle)
}

@Composable
internal fun WriterAction(@DrawableRes icon: Int, @StringRes title: Int, enabled: Boolean = true,
                          primary: Boolean = false, click: () -> Unit) {
    WriterAction(icon, stringResource(title), enabled, primary, click)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WriterAction(@DrawableRes icon: Int, label: String, enabled: Boolean = true,
                          primary: Boolean = false, click: () -> Unit) {
    TooltipBox(positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } }, state = rememberTooltipState(), focusable = false) {
        val modifier = Modifier.size(48.dp).semantics { contentDescription = label }
        if (primary) FilledIconButton(click, modifier, enabled = enabled, shape = control) { Symbol(icon) }
        else IconButton(click, modifier, enabled = enabled) { Symbol(icon) }
    }
}

@Composable
private fun WorkspaceInput(enabled: Boolean, actions: @Composable (WriterWorkspace?) -> Unit) {
    var username by remember { mutableStateOf("") }
    val workspace = remember(username) { WriterWorkspace.from(username) }
    Field(username, { username = it }, stringResource(R.string.writer_username), enabled = enabled,
        keyboard = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false))
    Text(workspace?.directory ?: stringResource(R.string.writer_username_hint), style = type.bodySmall,
        color = if (username.isNotEmpty() && workspace == null) palette.error else palette.onSurfaceVariant)
    actions(workspace)
}

@Composable
private fun PairingInput(link: String, preview: String?, enabled: Boolean, update: (String) -> Unit, connect: (WriterWorkspace) -> Unit) {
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
    Field(link, { problem = null; update(it) }, stringResource(R.string.writer_link), enabled = enabled,
        transformation = PasswordVisualTransformation(), keyboard = KeyboardOptions(keyboardType = KeyboardType.Password))
    if (preview != null) Text(stringResource(R.string.writer_verify, preview),
        Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.titleSmall)
    WorkspaceInput(enabled) { workspace ->
        Row(Modifier.fillMaxWidth()) {
            WriterAction(R.drawable.ms_qr_code_scanner, R.string.writer_scan, enabled) {
                problem = null
                when {
                    !context.packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA) -> problem = R.string.writer_camera_error
                    context.cameraAllowed() -> scanning = true
                    else -> permission.launch(Manifest.permission.CAMERA)
                }
            }
            WriterAction(R.drawable.ms_content_paste, R.string.writer_paste, enabled) {
                val clip = context.readClip()?.takeIf { it.itemCount == 1 }?.getItemAt(0)
                accept(clip?.text?.toString().orEmpty())
            }
            Spacer(Modifier.weight(1f))
            WriterAction(R.drawable.ms_check, R.string.writer_pair, enabled && preview != null && workspace != null, primary = true) {
                workspace?.let(connect)
            }
        }
    }
    if (problem != null || preview == null && link.isNotBlank()) {
        Text(stringResource(problem ?: R.string.writer_invalid), color = palette.error)
    }
    if (scanning) PairingCamera({ scanning = false }) { scanning = false; accept(it) }
}
