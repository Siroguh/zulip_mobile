package chat.rill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val LocalUserGroups = staticCompositionLocalOf<UserGroups> { error("No workspace") }

private class GroupPage {
    val list = LazyListState()
    var filter by mutableStateOf("")
        private set
    fun search(value: String) {
        if (filter.trim() != value.trim()) list.requestScrollToItem(0)
        filter = value
    }
}

@Composable
internal fun GroupsDialog(groups: UserGroups, me: Person, dispatch: (Action) -> Unit) {
    val state by groups.state.collectAsStateWithLifecycle()
    val path = state.path ?: return
    val selected = state.selected
    val directory = state.directory
    // Keep a page for each ancestor, and drop descendants as soon as Back pops them.
    var page = remember { GroupPage() }
    for (id in path) page = remember(id) { GroupPage() }
    var inactive by remember { mutableStateOf(false) }
    val query = page.filter.trim()
    val hidden = LocalMutedUsers.current
    val edit = state.edit
    if (edit != null && directory != null) {
        GroupEditor(groups, state, edit, directory, me.id)
        return
    }
    val results = remember(directory, path, inactive, query) {
        if (path.isEmpty()) directory?.browser?.matching(inactive, query).orEmpty() else emptyList()
    }
    val members = remember(directory, selected) { selected?.let { directory?.members(it.id) }.orEmpty() }
    val rows = remember(directory, selected, members, hidden) {
        val children = if (directory != null && selected != null) selected.subgroups.mapNotNull(directory.groups::get) else emptyList()
        GroupRows(children, if (hidden.isEmpty()) members else members.filterNot { it.id in hidden })
    }
    val matching = remember(rows, query) { rows.matching(query) }
    val canMessage = remember(directory, selected, hidden, me) {
        selected != null && !directory?.recipients(selected.id, me.id, hidden).isNullOrEmpty()
    }
    AlertDialog(onDismissRequest = groups::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(selected?.displayName ?: stringResource(R.string.user_groups), Modifier.weight(1f), style = type.titleLarge)
            if (!state.loading && state.problem == null) GroupMenu(state, me.id, groups::begin)
        } },
        text = { key(path) { Column(Modifier.fillMaxWidth()) {
            if (directory != null && state.problem == null && (path.isEmpty() || selected != null)) {
                Field(page.filter, page::search, stringResource(if (path.isEmpty()) R.string.filter_groups else R.string.filter_members),
                    icon = R.drawable.ms_search) {
                    if (page.filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { page.search("") }
                }
                if (path.isEmpty()) FilterChip(inactive, {
                    inactive = !inactive
                    page.list.requestScrollToItem(0)
                }, label = { Text(stringResource(R.string.inactive_groups)) })
            }
            LazyColumn(Modifier.fillMaxWidth(), state = page.list) {
                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                state.problem?.let { problem -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProblemText(problem, Modifier.weight(1f))
                        TextButton(groups::load) { Text(stringResource(R.string.retry)) }
                    }
                } }
                if (directory == null || state.problem != null) return@LazyColumn
                if (path.isEmpty()) {
                    if (results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it.id }) { group ->
                        GroupRow(group.name, group.description) { groups.select(group.id) }
                    }
                } else if (selected == null) {
                    if (!state.loading) item { Text(stringResource(R.string.group_missing)) }
                } else {
                    item {
                        if (!selected.system && selected.description.isNotBlank()) Text(selected.description, style = type.bodyMedium)
                        if (selected.inactive) Text(stringResource(R.string.inactive_group), style = type.labelSmall)
                    }
                    items(matching.groups, key = { "sub:${it.id}" }) { child ->
                        GroupRow(child.displayName, stringResource(if (child.system) R.string.group_role else R.string.subgroup)) { groups.select(child.id) }
                    }
                    if (rows.people.size != members.size) item { Text(stringResource(R.string.hidden_members), style = type.bodySmall) }
                    if (matching.people.isEmpty() && matching.groups.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(matching.people, key = { it.id }) { person ->
                        GroupRow(person.name, if (person.id in selected.members) "" else stringResource(R.string.inherited_member)) {
                            dispatch(Action.ViewProfile(person))
                        }
                    }
                }
            }
        } } }, confirmButton = {
            if (canMessage && selected != null) TextButton({ dispatch(Action.MessageGroup(selected.id)) },
                enabled = !state.loading && state.problem == null) { Text(stringResource(R.string.message_group)) }
            else TextButton(groups::close) { Text(stringResource(R.string.close)) }
        }, dismissButton = {
            if (path.isNotEmpty()) TextButton(groups::back) { Text(stringResource(R.string.back)) }
        })
}

@Composable
internal fun GroupRow(title: String, subtitle: String, enabled: Boolean = true, click: () -> Unit) {
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled = enabled, onClick = click).padding(vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, style = type.titleSmall, color = palette.onSurface)
            if (subtitle.isNotBlank()) Text(subtitle, style = type.bodySmall, color = palette.onSurfaceVariant)
        }
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
}
