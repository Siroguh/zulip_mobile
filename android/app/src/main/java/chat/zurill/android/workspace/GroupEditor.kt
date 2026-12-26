package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val GroupAction.label get() = when (this) {
    GroupAction.Create -> R.string.create_group
    GroupAction.Edit -> R.string.edit_group
    GroupAction.Members -> R.string.manage_members
    GroupAction.Join -> R.string.join_group
    GroupAction.Leave -> R.string.leave_group
    GroupAction.Deactivate -> R.string.deactivate_group
    GroupAction.Reactivate -> R.string.reactivate_group
}

@Composable
internal fun GroupMenu(state: GroupState, me: Long, begin: (GroupAction) -> Unit) {
    val actions = GroupAction.entries.filter { state.can(it, me) }
    if (actions.isEmpty()) return
    if (GroupAction.Create in actions) {
        Tool(R.drawable.ms_add, stringResource(R.string.create_group)) { begin(GroupAction.Create) }
        return
    }
    var menu by remember(state.path) { mutableStateOf(false) }
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.group_actions)) { menu = true }
        DropdownMenu(menu, { menu = false }, containerColor = palette.surface) {
            for (action in actions) DropdownMenuItem(text = { Text(stringResource(action.label)) }, onClick = {
                menu = false
                begin(action)
            })
        }
    }
}

@Composable
internal fun GroupEditor(groups: UserGroups, state: GroupState, edit: GroupEdit, directory: GroupDirectory, me: Long) {
    val input = edit.input
    val creating = edit.action == GroupAction.Create
    val details = creating || edit.action == GroupAction.Edit
    val members = creating || edit.action == GroupAction.Members
    val rules = state.settings?.rules.orEmpty().filterKeys { creating || edit.original?.permission(it) != null }
    var permissions by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    val list = rememberLazyListState()
    val picker by groups.subscribers.state.collectAsStateWithLifecycle()
    picker?.let {
        MemberPickerDialog(groups.subscribers, it, R.string.from_channel, stringResource(R.string.copy_to_group),
            R.string.use_selection, groups::includeSubscribers)
        return
    }
    if (permissions && rules.isNotEmpty()) {
        GroupPermissionsDialog(input, directory, rules, me, groups::update) { permissions = false }
        return
    }
    val duplicate = remember(directory, edit.action, input.name) { edit.duplicate(directory) }
    val hidden = LocalMutedUsers.current
    val enabled = !state.saving && state.can(edit.action, me)
    val candidates = remember(directory, input.id, members, hidden) {
        if (members) GroupRows(directory.browser.candidates(input.id),
            if (hidden.isEmpty()) directory.people else directory.people.filterNot { it.id in hidden }) else null
    }
    val rows = remember(candidates, filter.trim()) { candidates?.matching(filter) }
    AlertDialog(onDismissRequest = groups::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(edit.action.label), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (state.saving) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (!state.can(edit.action, me)) ProblemText(Problem.Forbidden)
            LazyColumn(state = list, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (details) item {
                    Field(input.name, { groups.update(input.copy(name = it)) }, stringResource(R.string.group_name), enabled = enabled)
                    if (duplicate) Text(stringResource(R.string.duplicate_group), color = palette.error, style = type.bodySmall)
                    Field(input.description, { groups.update(input.copy(description = it)) }, stringResource(R.string.channel_description),
                        Modifier.padding(top = 8.dp), maxLines = 4, enabled = enabled && !input.inactive)
                    if (rules.isNotEmpty() && !input.inactive) TextButton({ permissions = true }, enabled = enabled) {
                        Text(stringResource(R.string.group_permissions))
                    }
                }
                if (rows != null) {
                    val add = enabled && state.canChangeMember(true, me)
                    val remove = enabled && state.canChangeMember(false, me)
                    item {
                        Text(stringResource(R.string.member_counts, input.members.size, input.subgroups.size),
                            Modifier.padding(vertical = 8.dp), style = type.titleSmall)
                        Text(stringResource(R.string.direct_members_note), style = type.bodySmall, color = palette.onSurfaceVariant)
                        if (add) TextButton(groups::browseSubscribers) { Text(stringResource(R.string.from_channel)) }
                        Field(filter, { filter = it }, stringResource(R.string.filter_members), Modifier.padding(top = 10.dp), icon = R.drawable.ms_search) {
                            if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter = "" }
                        }
                    }
                    if (rows.groups.isEmpty() && rows.people.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(rows.groups, key = { "sub:${it.id}" }) { child ->
                        val selected = child.id in input.subgroups
                        val original = child.id in edit.original?.subgroups.orEmpty()
                        val label = stringResource(if (child.system) R.string.group_role else R.string.subgroup)
                        MemberChoice(child.displayName, label, selected, if (original) remove else add) {
                            groups.update(input.copy(subgroups = if (selected) input.subgroups - child.id else input.subgroups + child.id))
                        }
                    }
                    items(rows.people, key = { it.id }) { person ->
                        val selected = person.id in input.members
                        val original = person.id in edit.original?.members.orEmpty()
                        MemberChoice(person.displayName(), "#${person.id}", selected, if (original) remove else add) {
                            groups.update(input.copy(members = if (selected) input.members - person.id else input.members + person.id))
                        }
                    }
                } else if (!details) item {
                    val message = when (edit.action) {
                        GroupAction.Join -> R.string.confirm_group_join
                        GroupAction.Leave -> R.string.confirm_group_leave
                        GroupAction.Deactivate -> R.string.confirm_group_deactivate
                        else -> R.string.confirm_group_reactivate
                    }
                    Text(stringResource(message, input.name))
                }
            }
        } }, confirmButton = {
            TextButton(groups::save, enabled = enabled && edit.changed && !duplicate) {
                Text(stringResource(if (!creating && (members || details)) R.string.save else edit.action.label))
            }
        }, dismissButton = { TextButton(groups::back, enabled = !state.saving) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun MemberChoice(name: String, kind: String, selected: Boolean, enabled: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(selected, enabled, Role.Checkbox) { toggle() },
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(selected, onCheckedChange = null, enabled = enabled)
        Text(name, Modifier.weight(1f).padding(horizontal = 10.dp), style = type.bodyMedium)
        Text(kind, style = type.bodySmall, color = palette.onSurfaceVariant)
    }
}
