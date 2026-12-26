package chat.zurill.android.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.FileNotFoundException

internal fun ContentResolver.document(uri: Uri): Upload {
    require(uri.scheme == ContentResolver.SCHEME_CONTENT)
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    val metadata = query(uri, projection, null, null, null)?.use { cursor ->
        if (!cursor.moveToFirst()) return@use null
        val name = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME).takeIf { it >= 0 }?.let(cursor::getString)
        val size = cursor.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !cursor.isNull(it) }?.let(cursor::getLong)
        name to size
    }
    val name = metadata?.first.orEmpty().substringAfterLast('/').substringAfterLast('\\')
        .filterNot { it.isISOControl() || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }.ifBlank { "upload" }
    require(name.length <= 1024)
    return Upload(name, getType(uri), metadata?.second?.takeIf { it >= 0 }) {
        openInputStream(uri) ?: throw FileNotFoundException()
    }
}

@Composable
internal fun ComposerMenu(store: WorkspaceStore, editing: Boolean, draft: String, call: (() -> Unit)?,
                          chat: Conversation?, previewImages: Boolean, startAnother: ((LocalDraft) -> Unit)?, write: (() -> Unit)?, saved: SavedComposer?,
                          widget: (String) -> Unit, emoji: () -> Unit, gif: (() -> Unit)?, uploadLimitMiB: Int?, canAttach: Boolean,
                          format: (Format) -> Unit, pasteFormula: () -> Unit, pasteFormatted: () -> Unit, action: () -> Unit,
                          globalTime: () -> Unit, mention: () -> Unit, channelLink: () -> Unit,
                          sendLater: (() -> Unit)?, sendKeys: (() -> Unit)?, expand: (() -> Unit)?, snippets: (() -> Unit)?) {
    val tools = saved?.tools ?: if (editing) store.editTools else store.composer
    val panel by tools.panel.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val pick = rememberAttachmentPicker(tools)
    val camera = remember(context) { context.hasCameraApp() }
    val uploadsAllowed = canAttach && uploadLimitMiB != 0
    var menu by remember { mutableStateOf(false) }
    val menuScroll = rememberScrollState()
    LaunchedEffect(menu) { if (menu) menuScroll.scrollTo(0) }
    var moreFormatting by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf<WidgetKind?>(null) }
    building?.let { kind ->
        WidgetComposer(kind, close = { building = null }, insert = { building = null; widget(it) })
    }
    Box {
        Tool(R.drawable.ms_add, stringResource(R.string.composer_tools)) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, scrollState = menuScroll, containerColor = palette.surface,
            shape = MaterialTheme.shapes.large) {
            if (expand != null) DropdownMenuItem(text = { Text(stringResource(R.string.expand_composer)) },
                onClick = { menu = false; expand() })
            if (saved != null && draft.isNotBlank()) DropdownMenuItem(text = { Text(stringResource(R.string.preview_with_zulip)) },
                onClick = { menu = false; tools.preview(draft, destination = chat) })
            if (!editing && draft.isNotBlank()) {
                DropdownMenuItem(text = { Text(stringResource(R.string.preview_message)) },
                    onClick = { menu = false; tools.preview(draft, editing, chat) })
                DropdownMenuItem(text = { Text(stringResource(R.string.send_later)) }, enabled = sendLater != null,
                    onClick = { menu = false; sendLater?.invoke() })
            }
            if (write != null) DropdownMenuItem(text = { Text(stringResource(R.string.write_opencode)) },
                onClick = { menu = false; write() })
            if (!editing && draft.isNotBlank()) DropdownMenuItem(text = { Text(stringResource(R.string.change_destination)) },
                enabled = store.quotes.canMoveDraft, onClick = { menu = false; store.quotes.moveDraft() })
            if (!editing && chat != null) {
                val lookup by store.lookup.state.collectAsStateWithLifecycle()
                DropdownMenuItem(text = { Text(stringResource(if (lookup == null) R.string.lookup_messages else R.string.go_to_conversation)) },
                    onClick = { menu = false; if (lookup == null) store.lookup.open() else store.lookup.close() })
                val drafts by store.localDrafts.collectAsStateWithLifecycle()
                val current = drafts.find { it.key == chat.key && it.text == draft }
                if (startAnother != null && current?.movable == true) DropdownMenuItem(
                    text = { Text(stringResource(R.string.start_another_draft)) }, onClick = { menu = false; startAnother(current) })
                val count = drafts.count { it.chat.key == chat.key }
                DropdownMenuItem(text = { Text(if (count > 0) stringResource(R.string.local_drafts_count, count)
                    else stringResource(R.string.local_drafts)) }, onClick = { menu = false; store.browseDrafts(true) })
            }
            DropdownMenuItem(text = { Column {
                Text(stringResource(R.string.upload_files))
                if (uploadLimitMiB != null) Text(stringResource(R.string.upload_limit, uploadLimitMiB), style = type.bodySmall)
            } }, enabled = uploadsAllowed, onClick = { menu = false; pick(AttachmentSource.Files) })
            DropdownMenuItem(text = { Text(stringResource(R.string.pick_media)) }, enabled = uploadsAllowed,
                onClick = { menu = false; pick(AttachmentSource.Media) })
            if (gif != null) DropdownMenuItem(text = { Text(stringResource(R.string.insert_gif)) }, enabled = canAttach,
                onClick = { menu = false; gif() })
            if (camera) DropdownMenuItem(text = { Text(stringResource(R.string.take_photo)) }, enabled = uploadsAllowed,
                onClick = { menu = false; pick(AttachmentSource.Camera) })
            DropdownMenuItem(text = { Text(stringResource(R.string.paste_formatted)) }, onClick = { menu = false; pasteFormatted() })
            DropdownMenuItem(text = { Text(stringResource(R.string.paste_files)) }, enabled = uploadsAllowed,
                onClick = { menu = false; context.pasteFiles(tools) })
            DropdownMenuItem(text = { Text(stringResource(R.string.uploads)) }, onClick = { menu = false; (saved?.uploads ?: store.uploads).open() })
            DropdownMenuItem(text = { Text(stringResource(R.string.more_formatting)) },
                trailingIcon = { Symbol(R.drawable.ms_chevron_right) }, onClick = { menu = false; moreFormatting = true })
            if (snippets != null) DropdownMenuItem(text = { Text(stringResource(R.string.saved_snippets)) },
                onClick = { menu = false; snippets() })
            DropdownMenuItem(text = { Text(stringResource(if (draft.hasActionPrefix()) R.string.remove_action else R.string.write_action)) },
                onClick = { menu = false; action() })
            DropdownMenuItem(text = { Text(stringResource(R.string.mention_person_group)) }, onClick = { menu = false; mention() })
            DropdownMenuItem(text = { Text(stringResource(R.string.link_channel_topic)) }, onClick = { menu = false; channelLink() })
            DropdownMenuItem(text = { Text(stringResource(R.string.insert_emoji)) },
                onClick = { menu = false; emoji() })
            DropdownMenuItem(text = { Text(stringResource(R.string.global_time)) }, onClick = { menu = false; globalTime() })
            if (call != null) DropdownMenuItem(text = { Text(stringResource(R.string.add_call)) }, onClick = { menu = false; call() })
            if ((!editing || saved != null) && draft.isBlank()) WidgetKind.entries.forEach { kind ->
                DropdownMenuItem(text = { Text(stringResource(kind.createLabel)) }, onClick = { menu = false; building = kind })
            }
            if (sendKeys != null) DropdownMenuItem(text = { Text(stringResource(R.string.send_keys)) }, onClick = { menu = false; sendKeys() })
            if (!editing && LocalSavedFeatures.current.serverDrafts) {
                HorizontalDivider(color = palette.outlineVariant)
                DropdownMenuItem(text = { Text(stringResource(R.string.server_drafts)) },
                    onClick = { menu = false; store.library.open(CollectionKind.Drafts) })
            }
        }
        DropdownMenu(expanded = moreFormatting, onDismissRequest = { moreFormatting = false }, containerColor = palette.surface) {
            DropdownMenuItem(text = { Text(stringResource(R.string.md_block)) }, onClick = { moreFormatting = false; format(Format.CodeBlock) })
            DropdownMenuItem(text = { Text(stringResource(R.string.md_math)) }, onClick = { moreFormatting = false; format(Format.Math) })
            DropdownMenuItem(text = { Text(stringResource(R.string.paste_formula)) }, onClick = { moreFormatting = false; pasteFormula() })
        }
    }
    val active = panel ?: return
    if (active is ComposerPanel.Files) {
        ReviewFiles(active, tools, editing, uploadLimitMiB, canAttach)
        return
    }
    AlertDialog(onDismissRequest = tools::close, containerColor = palette.surface,
        title = { if (active is ComposerPanel.Preview) Text(stringResource(R.string.preview_message), style = type.titleLarge) },
        text = {
            when (active) {
                ComposerPanel.Working -> LinearProgressIndicator(Modifier.fillMaxWidth())
                ComposerPanel.TooManyFiles -> Text(stringResource(R.string.upload_count_error, MAX_UPLOAD_FILES))
                is ComposerPanel.Failed -> ProblemText(active.problem)
                is ComposerPanel.Preview -> Box(Modifier.verticalScroll(rememberScrollState())) {
                    val widget = active.widget
                    if (widget != null) WidgetCard(widget)
                    else CompositionLocalProvider(LocalEditPreview provides editing) {
                        val author = store.client.me.takeIf { active.action }
                        key(store, active.html, author) {
                            val body by produceState<MessageBody?>(null) {
                                value = withContext(Dispatchers.Default) { MessageBody(active.html, actionAuthor = author) }
                            }
                            body?.let { ReviewBody(it, store.client.uploadHost, previewImages) } ?: LinearProgressIndicator(Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }, confirmButton = { TextButton(tools::close) {
            Text(stringResource(if (active == ComposerPanel.Working) R.string.cancel else R.string.close))
        } })
}
