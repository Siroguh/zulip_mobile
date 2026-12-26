package chat.zurill.android.workspace

import android.content.res.Resources
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun RolePermissionsDialog(directory: GroupDirectory, enabled: Boolean, select: (UserGroup) -> Unit, back: () -> Unit) {
    val roles = remember(directory) { directory.groups.values.filter { it.system && it.canReviewPermissions() }.sortedBy { it.displayName } }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.role_permissions), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth()) {
            if (roles.isEmpty()) item { Text(stringResource(R.string.empty)) }
            items(roles, key = { it.id }) { role -> GroupRow(role.displayName, "#${role.id}", enabled) { select(role) } }
        } }, confirmButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
}

private val PermissionTarget.label get() = when (this) {
    is PermissionTarget.Organization -> rule.label
    is PermissionTarget.Stream -> rule.label
    is PermissionTarget.Group -> rule.label
}

private fun PermissionTarget.scope(resources: Resources) = when (this) {
    is PermissionTarget.Organization -> resources.getString(R.string.organization_permissions)
    is PermissionTarget.Stream -> resources.getString(R.string.assigned_channel, channel.name, channel.id)
    is PermissionTarget.Group -> resources.getString(R.string.assigned_group, name, id)
}

private fun UserGroup.identity() = "$displayName (#$id)"

@Composable
private fun AssignedPermission.description(): String {
    val lines = mutableListOf<String>()
    if (direct) lines.add(stringResource(R.string.assigned_direct))
    if (inheritedFrom.isNotEmpty()) lines.add(stringResource(R.string.assigned_inherited, inheritedFrom.joinToString { it.identity() }))
    if (direct && removal == null) lines.add(stringResource(if (requiresGrant) R.string.assigned_required else R.string.assigned_read_only))
    return lines.joinToString("\n")
}

@Composable
internal fun AssignedPermissionsDialog(panel: AssignmentPanel, store: AssignedPermissions) {
    val resources = LocalResources.current
    val review = panel.review
    var filter by remember { mutableStateOf("") }
    val list = key(filter.trim()) { rememberLazyListState() }
    var selection by remember(panel) { mutableStateOf<AssignedPermission?>(null) }
    val selected = selection
    if (review != null && selected != null) {
        val back = { selection = null }
        val target = selected.target
        val directory = review.directory
        val hidden = LocalMutedUsers.current
        val names = remember(directory, hidden) { directory.people.filterNot { it.id in hidden }.associate { it.id to it.name } }
        fun LazyListScope.audience(value: GroupPermission) {
            items(value.groups.toList()) { id ->
                val group = directory.groups[id]
                val label = stringResource(if (group?.system == true) R.string.group_role else R.string.mention_group)
                Text("$label · ${group?.identity() ?: "#$id"}")
            }
            items(value.users.toList()) { id -> Text(stringResource(R.string.assigned_person, names[id]?.let { "$it (#$id)" } ?: "#$id")) }
        }
        AlertDialog(onDismissRequest = back, containerColor = palette.surface,
            title = { Text(stringResource(target.label), style = type.titleLarge) },
            text = { LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    Text(store.organization, style = type.bodyMedium)
                    Text(target.scope(resources), style = type.titleMedium)
                    Text(review.principal.identity(), style = type.titleSmall)
                    Text(selected.description(), style = type.bodySmall)
                    HorizontalDivider(Modifier.padding(vertical = 10.dp), color = palette.outlineVariant)
                    Text(stringResource(R.string.channel_rule_current), style = type.titleSmall)
                }
                audience(selected.current)
                selected.removal?.let { next ->
                    item { Text(stringResource(R.string.channel_rule_new), Modifier.padding(top = 8.dp), style = type.titleSmall) }
                    audience(next)
                    item {
                        Text(stringResource(R.string.assigned_confirm, review.principal.identity()), Modifier.padding(vertical = 8.dp))
                        when (target) {
                            is PermissionTarget.Stream -> PermissionHint(target.rule, target.channel.private)
                            is PermissionTarget.Organization -> {
                                Text(stringResource(R.string.org_permission_scope), style = type.bodySmall)
                                target.rule.hint?.let { Text(stringResource(it), style = type.bodySmall) }
                            }
                            is PermissionTarget.Group -> if (target.rule == GroupRule.Manage)
                                Text(stringResource(R.string.assigned_manage_warning), style = type.bodySmall)
                        }
                    }
                }
            } }, confirmButton = {
                if (selected.removal != null) TextButton({ store.remove(panel, selected) }) {
                    Text(stringResource(R.string.assigned_remove), color = palette.error)
                }
            }, dismissButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
        return
    }
    AlertDialog(onDismissRequest = store::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.assigned_permissions), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(panel.selected.identity(), style = type.titleMedium)
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            if (panel.changed) Text(stringResource(R.string.assigned_changed), color = palette.error)
            if (panel.unconfirmed) Text(stringResource(R.string.assigned_unconfirmed), color = palette.error)
            panel.removed?.let { Text(stringResource(R.string.assigned_removed, stringResource(it.label), it.scope(resources))) }
            if (review != null) {
                Field(filter, { filter = it }, stringResource(R.string.org_filter), icon = R.drawable.ms_search) {
                    if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { filter = "" }
                }
                val query = filter.trim()
                val results = remember(review, query, resources) { review.assignments.filter { row ->
                    query.isEmpty() || resources.getString(row.target.label).contains(query, true) || row.target.scope(resources).contains(query, true)
                } }
                LazyColumn(state = list) {
                    item { Text(stringResource(R.string.assigned_hint), Modifier.padding(vertical = 8.dp), style = type.bodySmall) }
                    if (results.isEmpty()) item { Text(stringResource(if (query.isBlank()) R.string.assigned_none else R.string.no_matches)) }
                    items(results) { row ->
                        GroupRow(stringResource(row.target.label), row.target.scope(resources) + "\n" + row.description()) { selection = row }
                    }
                }
            }
        } }, confirmButton = { TextButton(store::close, enabled = !panel.saving) { Text(stringResource(R.string.back)) } },
        dismissButton = { TextButton(store::refresh, enabled = !panel.busy) { Text(stringResource(R.string.refresh)) } })
}
