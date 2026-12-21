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
internal val UserGroup.displayName get() = if (system) description.ifBlank { name } else name

@Composable
internal fun GroupsDialog(groups: UserGroups, me: Person, dispatch: (Action) -> Unit) {
    val state by groups.state.collectAsStateWithLifecycle()
    val path = state.path ?: return
    val selected = state.selected
    val directory = state.directory
    var filter by remember(path) { mutableStateOf("") }
    var inactive by remember { mutableStateOf(false) }
    val query = filter.trim()
    val hidden = LocalMutedUsers.current
    val edit = state.edit
    if (edit != null && directory != null) {
        GroupEditor(groups, state, edit, directory, me.id)
        return
    }
    val members = remember(directory, selected) { selected?.let { directory?.members(it.id) }.orEmpty() }
    val canMessage = remember(directory, selected, hidden, me) {
        selected != null && !directory?.recipients(selected.id, me.id, hidden).isNullOrEmpty()
    }
    AlertDialog(onDismissRequest = groups::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(selected?.displayName ?: stringResource(R.string.user_groups), Modifier.weight(1f), style = type.titleLarge)
            if (!state.loading && state.problem == null) GroupMenu(state, me.id, groups::begin)
        } },
        text = { key(path) {
            LazyColumn(Modifier.fillMaxWidth()) {
                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                state.problem?.let { problem -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProblemText(problem, Modifier.weight(1f))
                        TextButton(groups::load) { Text(stringResource(R.string.retry)) }
                    }
                } }
                if (directory == null || state.problem != null) return@LazyColumn
                if (path.isEmpty()) {
                    item {
                        Field(filter, { filter = it }, stringResource(R.string.filter_groups), icon = R.drawable.ms_search)
                        FilterChip(inactive, { inactive = !inactive }, label = { Text(stringResource(R.string.inactive_groups)) })
                    }
                    val results = directory.groups.values.filter { !it.system && it.inactive == inactive &&
                        (it.name.contains(query, true) || it.description.contains(query, true)) }.sortedBy { it.name.lowercase() }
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
                        Field(filter, { filter = it }, stringResource(R.string.filter_members), Modifier.padding(vertical = 12.dp), icon = R.drawable.ms_search)
                    }
                    val children = selected.subgroups.mapNotNull(directory.groups::get).filter { it.displayName.contains(query, true) }
                    items(children, key = { "sub:${it.id}" }) { child ->
                        GroupRow(child.displayName, stringResource(if (child.system) R.string.group_role else R.string.subgroup)) { groups.select(child.id) }
                    }
                    val visible = members.filter { it.id !in hidden && it.name.contains(query, true) }
                    if (members.any { it.id in hidden }) item { Text(stringResource(R.string.hidden_members), style = type.bodySmall) }
                    if (visible.isEmpty() && children.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(visible, key = { it.id }) { person ->
                        GroupRow(person.name, if (person.id in selected.members) "" else stringResource(R.string.inherited_member)) {
                            dispatch(Action.ViewProfile(person))
                        }
                    }
                }
            }
        } }, confirmButton = {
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
