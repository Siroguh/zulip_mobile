package chat.zurill.android.workspace

import android.text.format.Formatter
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun UploadsDialog(store: WorkspaceStore, state: Workspace, saved: SavedComposer? = null) {
    val uploads = saved?.uploads ?: store.uploads
    val current by uploads.state.collectAsStateWithLifecycle()
    val panel = current ?: return
    val posting = saved?.posting?.collectAsStateWithLifecycle()?.value
    val editing = saved != null || state.inspection?.detail == Detail.Edit
    val file = panel.selected
    val data = panel.snapshot
    val list = rememberLazyListState()
    var deleting by remember(file) { mutableStateOf(false) }
    if (deleting && file != null) {
        AlertDialog(onDismissRequest = { deleting = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.delete_file), style = type.titleLarge) },
            text = { Text(stringResource(R.string.file_warning, file.attachment.name, file.uses.size),
                Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton({ deleting = false; uploads.remove(file) }) {
                Text(stringResource(R.string.delete_file), color = palette.error)
            } },
            dismissButton = { TextButton({ deleting = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = uploads::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.uploads), Modifier.weight(1f), style = type.titleLarge)
            if (!panel.busy) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), uploads::refresh)
        } },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            panel.notice?.let { notice ->
                Text(stringResource(when (notice) {
                    UploadNotice.Changed -> R.string.uploads_changed
                    UploadNotice.Deleted -> R.string.uploads_deleted
                    UploadNotice.Unconfirmed -> R.string.uploads_unconfirmed
                }), style = type.bodyMedium, color = if (notice == UploadNotice.Deleted) palette.onSurface else palette.error)
            }
            when {
                file != null -> UploadDetails(file, panel.busy, state.mutesLoaded, uploads::message, editing,
                    when {
                        saved != null -> saved::attachUpload
                        editing || state.screen is Screen.Thread -> store::attachUpload
                        else -> null
                    }, posting == null && (saved?.canAttach() ?: store.canAttachUpload())) { deleting = true }
                data != null -> UploadList(data, panel.view, list, panel.busy, uploads::change, uploads::refresh)
                !panel.busy -> TextButton(uploads::refresh) { Text(stringResource(R.string.retry)) }
            }
        } },
        confirmButton = { TextButton(uploads::close) { Text(stringResource(R.string.close)) } },
        dismissButton = { if (file != null && !panel.busy) TextButton(uploads::back) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun sizeLabel(bytes: Long) = Formatter.formatShortFileSize(LocalContext.current, bytes)

@Composable
private fun UploadList(data: UploadSnapshot, view: UploadView, list: LazyListState, busy: Boolean, change: (UploadView) -> Unit, refresh: () -> Unit) {
    if (data.files.isEmpty()) {
        RefreshList(Modifier.fillMaxWidth(), list, busy, refresh) { item { Text(stringResource(R.string.uploads_empty)) } }
        return
    }
    val rows = remember(data.files, view) { view.rows(data.files) }
    fun filter(next: UploadView) {
        list.requestScrollToItem(0)
        change(next)
    }
    Field(view.query, { filter(view.copy(query = it)) }, stringResource(R.string.uploads_search),
        icon = R.drawable.ms_search, enabled = !busy) {
        if (view.query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter(view.copy(query = "")) }
    }
    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        var menu by remember { mutableStateOf(false) }
        Box {
            AssistChip({ menu = true }, { Text(stringResource(view.sortLabel)) }, enabled = !busy,
                trailingIcon = { Symbol(R.drawable.ms_chevron_right) })
            DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
                for (order in UploadOrder.entries) for (descending in listOf(true, false)) {
                    val choice = view.copy(order = order, descending = descending)
                    DropdownMenuItem(text = { Text(stringResource(choice.sortLabel)) },
                        modifier = Modifier.semantics { selected = choice == view }, onClick = { menu = false; filter(choice) })
                }
            }
        }
        FilterChip(view.unused, { filter(view.copy(unused = !view.unused)) }, { Text(stringResource(R.string.uploads_unused)) }, enabled = !busy)
    }
    RefreshList(Modifier.fillMaxWidth().heightIn(max = 400.dp), list, busy, refresh) {
        if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches), Modifier.padding(vertical = 12.dp)) }
        items(rows, key = OwnedFile::id) { file ->
            HorizontalDivider(color = palette.outlineVariant)
            Row(Modifier.fillMaxWidth().clickable(!busy) { change(view.copy(selected = file.id)) }.padding(vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(file.attachment.name, style = type.titleSmall, color = palette.onSurface, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Text("${sizeLabel(file.size)} · ${timeLabel(file.created, true)}", style = type.bodySmall)
                    Text(if (file.uses.isEmpty()) stringResource(R.string.uploads_unused) else
                        file.uses.take(3).joinToString(" · ", postfix = if (file.uses.size > 3) " …" else "") { "#$it" },
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                }
                Symbol(R.drawable.ms_chevron_right)
            }
        }
        item {
            HorizontalDivider(color = palette.outlineVariant)
            val total = remember(data) { data.files.sumOf { it.size } }
            Text(stringResource(R.string.uploads_total, data.files.size, sizeLabel(total)), Modifier.padding(top = 12.dp), style = type.bodySmall)
            data.organizationBytes?.let { Text(stringResource(R.string.uploads_org_total, sizeLabel(it)), style = type.bodySmall) }
        }
    }
}

private val UploadView.sortLabel get() = when (order) {
    UploadOrder.Date -> if (descending) R.string.uploads_newest else R.string.uploads_oldest
    UploadOrder.Name -> if (descending) R.string.uploads_name_za else R.string.uploads_name_az
    UploadOrder.Size -> if (descending) R.string.uploads_largest else R.string.uploads_smallest
    UploadOrder.Message -> if (descending) R.string.uploads_message_desc else R.string.uploads_message_asc
}

@Composable
private fun UploadDetails(file: OwnedFile, busy: Boolean, ready: Boolean, message: (Long) -> Unit, editing: Boolean,
                          attach: ((OwnedFile) -> Unit)?, canAttach: Boolean, delete: () -> Unit) {
    val downloads = LocalDownloads.current
    val item = file.attachment
    val media = item.isImage || item.isAudio || item.isVideo
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 440.dp)) {
        item {
            Text(item.name, style = type.titleMedium, color = palette.onSurface)
            Text("${sizeLabel(file.size)} · ${LocalClock.current.exact(file.created)}", style = type.bodySmall)
            Spacer(Modifier.height(16.dp))
            ActionButton(stringResource(if (media) R.string.uploads_preview else R.string.save_file), enabled = !busy) { downloads.open(item) }
            if (attach != null) {
                Spacer(Modifier.height(8.dp))
                ActionButton(stringResource(if (editing) R.string.attach_edit else R.string.attach), enabled = !busy && canAttach, secondary = true) { attach(file) }
            }
            if (editing) return@item
            TextButton(delete, enabled = !busy) { Text(stringResource(R.string.delete_file), color = palette.error) }
            HorizontalDivider(color = palette.outlineVariant)
            Text(if (file.uses.isEmpty()) stringResource(R.string.uploads_unlinked) else
                stringResource(R.string.uploads_references, file.uses.size), Modifier.padding(top = 12.dp), style = type.bodyMedium)
        }
        if (!editing) items(file.uses, key = { it }) { id ->
            TextButton({ message(id) }, enabled = ready && !busy) { Text(stringResource(R.string.uploads_message, id)) }
        }
    }
}
