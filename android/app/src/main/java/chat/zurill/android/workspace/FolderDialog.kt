package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun FolderHeading(name: String, count: Int, folded: Boolean, toggle: Boolean, unread: Boolean = false,
                          channel: Channel? = null, mark: (() -> Unit)? = null, click: () -> Unit) {
    val status = stringResource(if (folded) R.string.folder_collapsed else R.string.folder_expanded)
    val action = if (toggle) Modifier.clickable(onClick = click).semantics { stateDescription = status } else Modifier
    val label = if (unread) stringResource(R.string.unread_count, count) else count.toString()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).then(action).heightIn(min = 48.dp).padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (toggle) Symbol(R.drawable.ms_chevron_right, Modifier.rotate(if (folded) 0f else 90f), palette.onSurfaceVariant)
            if (channel?.private == true) ChannelSymbol(channel)
            Text(name, Modifier.weight(1f), style = type.titleSmall)
            if (mark == null) Text(label, style = type.labelSmall, color = palette.onSurfaceVariant)
        }
        if (mark != null) Text(label, Modifier.clickable(onClickLabel = stringResource(R.string.mark_destination_read, name), onClick = mark)
            .heightIn(min = 48.dp).wrapContentHeight().padding(horizontal = 16.dp), style = type.labelSmall, color = palette.onSurfaceVariant)
    }
}

@Composable
internal fun FolderPicker(folders: List<ChannelFolder>, selected: Long?, enabled: Boolean, change: (Long?) -> Unit) {
    if (folders.isEmpty() && selected == null) return
    var menu by remember { mutableStateOf(false) }
    val none = stringResource(R.string.no_folder)
    val name = folders.find { it.id == selected }?.name ?: selected?.let { "#$it" } ?: none
    Box {
        ActionButton(stringResource(R.string.folder_label, name), enabled, secondary = true) { menu = true }
        DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
            DropdownMenuItem(text = { Text(none) }, onClick = { menu = false; change(null) })
            folders.forEach { folder ->
                DropdownMenuItem(text = { Text(folder.name) }, onClick = { menu = false; change(folder.id) })
            }
        }
    }
}

@Composable
internal fun FolderDialog(folders: ChannelFolders, state: FolderState, organization: String, subscriptions: Collection<Subscription>,
                          preferences: Preferences) {
    val edit = state.edit
    val order = state.order
    val editing = edit != null || order != null
    val title = when {
        order != null -> R.string.reorder_folders
        edit == null -> R.string.channel_folders
        edit.archiveChange -> if (edit.input.archived) R.string.archive_folder else R.string.restore_folder
        edit.original == null -> R.string.create_folder
        else -> R.string.edit_folder
    }
    val inUse = edit?.input?.archived == true && subscriptions.any { it.folder == edit.input.id }
    AlertDialog(onDismissRequest = folders::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (state.loading || state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { problem -> Row(verticalAlignment = Alignment.CenterVertically) {
                ProblemText(problem, Modifier.weight(1f))
                if (!editing) TextButton(folders::refresh) { Text(stringResource(R.string.retry)) }
            } }
            when {
                order != null -> {
                    val items = state.items.associateBy { it.id }
                    LazyColumn {
                        item { Text(stringResource(R.string.folder_order_note), style = type.bodySmall) }
                        itemsIndexed(order, key = { _, id -> id }) { index, id ->
                            val item = items.getValue(id)
                            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(item.name, style = type.titleSmall)
                                    if (item.archived) Text(stringResource(R.string.archived_folder), style = type.bodySmall)
                                }
                                if (index > 0) Tool(R.drawable.ms_arrow_upward, stringResource(R.string.folder_up, item.name)) { folders.move(id, -1) }
                                if (index < order.lastIndex) Tool(R.drawable.ms_arrow_downward, stringResource(R.string.folder_down, item.name)) { folders.move(id, 1) }
                            }
                        }
                    }
                }
                edit == null -> FolderList(state, folders, organization, preferences)
                edit.archiveChange -> Text(stringResource(when {
                    inUse -> R.string.folder_in_use
                    edit.input.archived -> R.string.confirm_archive_folder
                    else -> R.string.confirm_restore_folder
                }, edit.input.name))
                else -> Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val input = edit.input
                    val limits = requireNotNull(state.limits)
                    Field(input.name, { folders.update(input.copy(name = it)) }, stringResource(R.string.folder_name), enabled = !state.saving)
                    if (state.duplicate) Text(stringResource(R.string.duplicate_folder), style = type.bodySmall, color = palette.error)
                    Limit(input.name, limits.name)
                    Field(input.description, { folders.update(input.copy(description = it)) }, stringResource(R.string.channel_description),
                        enabled = !state.saving, maxLines = 5)
                    Limit(input.description, limits.description)
                    DraftPreview(input.description, widgets = false, images = false)
                }
            }
        } }, confirmButton = {
            if (!editing) TextButton(folders::back) { Text(stringResource(R.string.close)) }
            else TextButton(folders::save, enabled = state.valid && !inUse) {
                Text(stringResource(if (edit?.archiveChange == true) title else R.string.save))
            }
        }, dismissButton = { if (editing) TextButton(folders::back, enabled = !state.saving) { Text(stringResource(R.string.cancel)) } })
}

@Composable
private fun Limit(value: String, limit: Int) {
    val length = value.codePointCount(0, value.length)
    Text("$length / $limit", style = type.bodySmall, color = if (length > limit) palette.error else palette.onSurfaceVariant)
}

@Composable
private fun FolderList(state: FolderState, folders: ChannelFolders, organization: String, preferences: Preferences) {
    var filter by remember { mutableStateOf("") }
    var archived by remember { mutableStateOf(false) }
    val visible = state.items.filter { it.archived == archived && it.name.contains(filter.trim(), true) }
    val settings by preferences.state.collectAsStateWithLifecycle()
    LazyColumn {
        item {
            val labels = mapOf(Preference.ChannelFolders to R.string.group_channels, Preference.InboxFolders to R.string.group_inbox)
            for ((key, label) in labels) settings.enabled(key)?.let { enabled ->
                Option(enabled, label, settings.saving == null) { preferences.set(key, Setting.Toggle(it)) }
            }
            if (settings.failed in labels) settings.problem?.let { ProblemText(it) }
            if (settings.saving in labels) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (labels.keys.any { it in settings.values }) Text(stringResource(R.string.folder_sync), style = type.bodySmall)
            if (state.admin) {
                TextButton({ folders.begin() }, enabled = !state.loading) { Text(stringResource(R.string.create_folder)) }
                if (state.items.size > 1 && state.limits?.reorder == true) TextButton(folders::reorder, enabled = !state.loading) {
                    Text(stringResource(R.string.reorder_folders))
                }
            }
            Field(filter, { filter = it }, stringResource(R.string.filter_folders), icon = R.drawable.ms_search)
            FilterChip(archived, { archived = !archived }, label = { Text(stringResource(R.string.archived_folders)) })
        }
        if (!state.loading && visible.isEmpty()) item { Text(stringResource(R.string.empty)) }
        items(visible, key = { it.id }) { folder ->
            HorizontalDivider(color = palette.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(folder.name, style = type.titleSmall)
                if (folder.rendered.isNotBlank()) MessageText(remember(folder) { MessageBody(folder.rendered) }, organization)
                else if (folder.description.isNotBlank()) MarkdownReview(folder.description, widgets = false, images = false)
                if (state.admin) Row {
                    TextButton({ folders.begin(folder) }, enabled = !state.loading) { Text(stringResource(R.string.edit)) }
                    TextButton({ folders.begin(folder, archive = true) }, enabled = !state.loading) {
                        Text(stringResource(if (archived) R.string.restore_folder else R.string.archive_folder))
                    }
                }
            }
        }
    }
}
