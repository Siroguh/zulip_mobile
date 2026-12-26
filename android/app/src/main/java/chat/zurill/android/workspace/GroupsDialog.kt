package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val LocalUserGroups = staticCompositionLocalOf<UserGroups> { error("No workspace") }

private val GroupFilter.label get() = when (this) {
    GroupFilter.Active -> R.string.active_groups
    GroupFilter.Joined -> R.string.joined_groups
    GroupFilter.Joinable -> R.string.joinable_groups
    GroupFilter.Roles -> R.string.group_roles
    GroupFilter.Deactivated -> R.string.inactive_groups
}

@Composable
private fun roleLabels() = mapOf(
    GroupRole.Owners to stringResource(R.string.owners),
    GroupRole.Administrators to stringResource(R.string.audience_admins),
    GroupRole.Moderators to stringResource(R.string.audience_moderators),
    GroupRole.FullMembers to stringResource(R.string.full_members),
    GroupRole.Members to stringResource(R.string.audience_members),
    GroupRole.Everyone to stringResource(R.string.audience_everyone),
)

private class GroupPage {
    val list = LazyListState()
    var directOnly by mutableStateOf(false)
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
    var filter by remember { mutableStateOf(GroupFilter.Active) }
    val browser = directory?.browser
    val listing = remember(browser, me.id, state.settings) { browser?.Listing(me.id, state.settings) }
    val roles = roleLabels()
    // Keep a page for each ancestor, and drop descendants as soon as Back pops them.
    var page = remember { GroupPage() }
    for (id in path) page = remember(id) { GroupPage() }
    val query = page.filter.trim()
    val hidden = LocalMutedUsers.current
    val assignments by groups.assignments.state.collectAsStateWithLifecycle()
    val supported = !state.settings?.rules.isNullOrEmpty() || !state.settings?.channelRules.isNullOrEmpty()
    var reviewRoles by remember(path) { mutableStateOf(false) }
    assignments?.let { AssignedPermissionsDialog(it, groups.assignments); return }
    if (reviewRoles && directory != null && supported && state.problem == null) {
        RolePermissionsDialog(directory, !state.loading, groups::reviewPermissions) { reviewRoles = false }
        return
    }
    val edit = state.edit
    if (edit != null && directory != null) {
        GroupEditor(groups, state, edit, directory, me.id)
        return
    }
    val results = remember(listing, path, filter, query, roles) {
        if (path.isEmpty()) listing?.matching(filter, query, roles).orEmpty() else emptyList()
    }
    val roster = remember(directory, selected, hidden, me) {
        if (directory == null || selected == null) null else GroupRoster(directory, selected, me.id, hidden)
    }
    val directOnly = page.directOnly && !selected?.subgroups.isNullOrEmpty()
    val matching = remember(roster, directOnly, query) { roster?.matching(directOnly, query) }
    AlertDialog(onDismissRequest = groups::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(selected?.directoryRole?.let(roles::get) ?: selected?.displayName ?: stringResource(R.string.user_groups),
                Modifier.weight(1f), style = type.titleLarge)
            if (!state.loading) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), groups::load)
            if (!state.loading && state.problem == null) GroupMenu(state, me.id, groups::begin)
        } },
        text = { key(path) { Column(Modifier.fillMaxWidth()) {
            if (directory != null && state.problem == null && (path.isEmpty() || selected != null)) {
                val hint = when {
                    path.isNotEmpty() -> R.string.filter_members
                    filter == GroupFilter.Roles -> R.string.filter_group_roles
                    else -> R.string.filter_groups
                }
                Field(page.filter, page::search, stringResource(hint), icon = R.drawable.ms_search) {
                    if (page.filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { page.search("") }
                }
                if (path.isEmpty()) {
                    val focus = LocalFocusManager.current
                    SelectSetting(R.string.group_filter, filter, GroupFilter.entries, true, { stringResource(it.label) }) {
                        focus.clearFocus()
                        if (filter != it) page.list.requestScrollToItem(0)
                        filter = it
                    }
                } else if (matching != null && selected != null) Row(verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (selected.subgroups.isNotEmpty()) FilterChip(directOnly, {
                        page.directOnly = !directOnly
                        page.list.requestScrollToItem(0)
                    }, label = { Text(stringResource(R.string.group_direct_only)) })
                    Text(stringResource(R.string.member_counts, matching.people.size, matching.groups.size),
                        Modifier.weight(1f).padding(vertical = 10.dp), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
            RefreshList(Modifier.fillMaxWidth(), page.list, state.loading, groups::load) {
                if (state.loading) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                state.problem?.let { problem -> item {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        ProblemText(problem, Modifier.weight(1f))
                        TextButton(groups::load) { Text(stringResource(R.string.retry)) }
                    }
                } }
                if (directory == null || state.problem != null) return@RefreshList
                if (path.isEmpty()) {
                    if (results.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(results, key = { it.id }) { group ->
                        val title = group.directoryRole?.let(roles::get) ?: group.name
                        GroupRow(title, group.description.takeUnless { it == title }.orEmpty()) { groups.select(group.id) }
                    }
                } else if (selected == null || roster == null || matching == null) {
                    if (!state.loading) item { Text(stringResource(R.string.group_missing)) }
                } else {
                    if (state.link?.permissions == true && path.size == 1) item {
                        val labels = permissionLabels(directory)
                        val rules = GroupRule.entries.filter { selected.permission(it) != null }
                        Text(stringResource(R.string.group_permissions), style = type.titleMedium)
                        if (rules.isEmpty()) Text(stringResource(R.string.unavailable_choice), style = type.bodySmall)
                        for (rule in rules) {
                            Text(stringResource(rule.label), Modifier.padding(top = 8.dp), style = type.titleSmall)
                            Text(labels(requireNotNull(selected.permission(rule)), false).ifBlank { stringResource(R.string.empty) },
                                style = type.bodyMedium)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 10.dp), color = palette.outlineVariant)
                    }
                    item {
                        if (!selected.system && selected.description.isNotBlank()) Text(selected.description, style = type.bodyMedium)
                        if (selected.inactive) Text(stringResource(R.string.inactive_group), style = type.labelSmall)
                        if (supported && selected.canReviewPermissions()) TextButton({ groups.reviewPermissions(selected) }, enabled = !state.loading) {
                            Text(stringResource(R.string.assigned_permissions))
                        }
                        if (roster.incomplete) Text(stringResource(R.string.group_incomplete), style = type.bodySmall)
                        if (roster.hidden) Text(stringResource(R.string.hidden_members), style = type.bodySmall)
                    }
                    items(matching.groups, key = { "sub:${it.id}" }) { child ->
                        val label = when {
                            child.id !in selected.subgroups -> R.string.nested_subgroup
                            child.system -> R.string.group_role
                            else -> R.string.subgroup
                        }
                        GroupRow(child.displayName, stringResource(label)) { groups.select(child.id) }
                    }
                    if (matching.people.isEmpty() && matching.groups.isEmpty()) item { Text(stringResource(R.string.empty)) }
                    items(matching.people, key = { it.id }) { person ->
                        GroupRow(person.displayName(), if (person.id in selected.members) "" else stringResource(R.string.inherited_member)) {
                            dispatch(Action.ViewProfile(person))
                        }
                    }
                }
            }
        } } }, confirmButton = {
            if (!roster?.recipients.isNullOrEmpty() && selected != null) TextButton({ dispatch(Action.MessageGroup(selected.id)) },
                enabled = !state.loading && state.problem == null) { Text(stringResource(R.string.message_group)) }
            else TextButton(groups::close) { Text(stringResource(R.string.close)) }
        }, dismissButton = {
            if (path.isNotEmpty()) TextButton(groups::back) { Text(stringResource(R.string.back)) }
            else if (supported && state.problem == null && directory != null) TextButton({ reviewRoles = true }, enabled = !state.loading) {
                Text(stringResource(R.string.role_permissions))
            }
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
