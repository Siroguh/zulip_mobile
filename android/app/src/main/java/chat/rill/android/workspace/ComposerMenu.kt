package chat.rill.android.workspace

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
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
        .filterNot { it.isISOControl() }.ifBlank { "upload" }
    return Upload(name, getType(uri), metadata?.second?.takeIf { it >= 0 }) {
        openInputStream(uri) ?: throw FileNotFoundException()
    }
}

@Composable
internal fun ComposerMenu(tools: ComposerTools, library: Library, organization: String, draft: String, call: (() -> Unit)?,
                          widget: (String) -> Unit, emoji: () -> Unit,
                          format: () -> Unit, globalTime: () -> Unit, mention: () -> Unit, channelLink: () -> Unit,
                          sendLater: (() -> Unit)?) {
    val panel by tools.panel.collectAsStateWithLifecycle()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) tools.upload { resolver.document(uri) }
    }
    var menu by remember { mutableStateOf(false) }
    var building by remember { mutableStateOf<WidgetKind?>(null) }
    building?.let { kind ->
        WidgetComposer(kind, close = { building = null }, insert = { building = null; widget(it) })
    }
    Box {
        Tool(R.drawable.ms_add, stringResource(R.string.composer_tools)) { menu = true }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, containerColor = palette.surface,
            shape = MaterialTheme.shapes.large) {
            DropdownMenuItem(text = { Text(stringResource(R.string.upload_file)) }, onClick = {
                menu = false
                picker.launch(arrayOf("*/*"))
            })
            DropdownMenuItem(text = { Text(stringResource(R.string.uploads)) }, onClick = { menu = false; tools.files() })
            DropdownMenuItem(text = { Text(stringResource(R.string.format_text)) }, onClick = { menu = false; format() })
            DropdownMenuItem(text = { Text(stringResource(R.string.mention_person_group)) }, onClick = { menu = false; mention() })
            DropdownMenuItem(text = { Text(stringResource(R.string.link_channel_topic)) }, onClick = { menu = false; channelLink() })
            if (LocalEmoji.current.active.isNotEmpty()) DropdownMenuItem(text = { Text(stringResource(R.string.custom_emoji)) },
                onClick = { menu = false; emoji() })
            DropdownMenuItem(text = { Text(stringResource(R.string.global_time)) }, onClick = { menu = false; globalTime() })
            if (call != null) DropdownMenuItem(text = { Text(stringResource(R.string.add_call)) }, onClick = { menu = false; call() })
            if (draft.isBlank()) WidgetKind.entries.forEach { kind ->
                DropdownMenuItem(text = { Text(stringResource(kind.createLabel)) }, onClick = { menu = false; building = kind })
            }
            DropdownMenuItem(text = { Text(stringResource(R.string.preview_message)) }, enabled = draft.isNotBlank(),
                onClick = { menu = false; tools.preview(draft) })
            DropdownMenuItem(text = { Text(stringResource(R.string.send_later)) }, enabled = draft.isNotBlank() && sendLater != null,
                onClick = { menu = false; sendLater?.invoke() })
            HorizontalDivider(color = palette.outlineVariant)
            CollectionKind.entries.filter(LocalSavedFeatures.current::available).forEach { kind ->
                DropdownMenuItem(text = { Text(stringResource(kind.label)) }, onClick = { menu = false; library.open(kind) })
            }
        }
    }
    val active = panel ?: return
    if (active is ComposerPanel.Files) {
        FilesDialog(active.items, tools)
        return
    }
    AlertDialog(onDismissRequest = tools::close, containerColor = palette.surface,
        title = { if (active is ComposerPanel.Preview) Text(stringResource(R.string.preview_message), style = type.titleLarge) },
        text = {
            when (active) {
                ComposerPanel.Working -> LinearProgressIndicator(Modifier.fillMaxWidth())
                is ComposerPanel.Failed -> ProblemText(active.problem)
                is ComposerPanel.Preview -> Box(Modifier.verticalScroll(rememberScrollState())) {
                    val widget = active.widget
                    if (widget != null) WidgetCard(widget)
                    else MessageText(remember(active.html) { MessageBody(active.html) }, organization)
                }
                is ComposerPanel.Files -> Unit
            }
        }, confirmButton = { TextButton(tools::close) {
            Text(stringResource(if (active == ComposerPanel.Working) R.string.cancel else R.string.close))
        } })
}

@Composable
private fun FilesDialog(files: List<OwnedFile>, tools: ComposerTools) {
    val downloads = LocalDownloads.current
    var deleting by remember(files) { mutableStateOf<OwnedFile?>(null) }
    val selected = deleting
    if (selected != null) {
        AlertDialog(onDismissRequest = { deleting = null }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.delete_file), style = type.titleLarge) },
            text = { Text(stringResource(R.string.file_warning, selected.attachment.name, selected.uses.size)) },
            confirmButton = { TextButton({ deleting = null; tools.remove(selected) }) {
                Text(stringResource(R.string.delete_file), color = palette.error)
            } },
            dismissButton = { TextButton({ deleting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = tools::close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.uploads), style = type.titleLarge) },
        text = {
            if (files.isEmpty()) Text(stringResource(R.string.empty))
            else LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
                items(files, key = { it.id }) { file ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(onClickLabel = stringResource(R.string.attach)) {
                            tools.insert(file.attachment)
                        }.padding(vertical = 12.dp)) {
                            Text(file.attachment.name, style = type.titleSmall, color = palette.onSurface)
                            Text("${Formatter.formatShortFileSize(LocalContext.current, file.size)} · ${timeLabel(file.created)}",
                                style = type.bodySmall, color = palette.onSurfaceVariant)
                        }
                        TextButton({ downloads.open(file.attachment) }) { Text(stringResource(R.string.save_file)) }
                        Tool(R.drawable.ms_close, stringResource(R.string.delete_file)) { deleting = file }
                    }
                    HorizontalDivider(color = palette.outlineVariant)
                }
            }
        }, confirmButton = { TextButton(tools::close) { Text(stringResource(R.string.close)) } })
}
