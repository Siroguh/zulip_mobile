package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

private val GroupRule.label get() = when (this) {
    GroupRule.Manage -> R.string.rule_manage
    GroupRule.Join -> R.string.rule_join
    GroupRule.Leave -> R.string.rule_leave
    GroupRule.Add -> R.string.rule_add
    GroupRule.Remove -> R.string.rule_remove
    GroupRule.Mention -> R.string.rule_mention
}

@Composable
internal fun GroupPermissionsDialog(input: UserGroup, directory: GroupDirectory, rules: Map<GroupRule, PermissionOptions>,
                                    me: Long, update: (UserGroup) -> Unit, close: () -> Unit) {
    var selected by remember { mutableStateOf<GroupRule?>(null) }
    val hidden = LocalMutedUsers.current
    val rule = selected
    if (rule != null && rule in rules) {
        val options = rules.getValue(rule)
        val initial = input.permission(rule) ?: options.initial(directory, me) ?: GroupPermission(emptySet(), emptySet())
        PermissionPicker(rule.label, options, initial, directory, { selected = null }) { value ->
            update(input.withPermission(rule, value))
            selected = null
        }
        return
    }
    val names = remember(directory, hidden) { directory.people.filter { it.id !in hidden }.associate { it.id to it.name } }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.group_permissions), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth()) {
            item { Text(stringResource(R.string.group_permission_hint), Modifier.padding(bottom = 12.dp), style = type.bodySmall) }
            items(rules.keys.toList()) { item ->
                val value = input.permission(item) ?: rules.getValue(item).initial(directory, me)
                val labels = value?.let { permission ->
                    permission.groups.map { directory.groups[it]?.displayName ?: "#$it" } + permission.users.map { names[it] ?: "#$it" }
                }.orEmpty()
                val summary = if (labels.isEmpty()) stringResource(R.string.organization_default) else labels.joinToString(limit = 4)
                GroupRow(stringResource(item.label), summary) { selected = item }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.done)) } })
}

@Composable
internal fun PermissionPicker(title: Int, options: PermissionOptions, initial: GroupPermission, directory: GroupDirectory,
                             close: () -> Unit, previous: GroupPermission? = null, accept: (GroupPermission) -> Unit) {
    var filter by remember { mutableStateOf("") }
    var value by remember { mutableStateOf(initial) }
    val hidden = LocalMutedUsers.current
    val query = filter.trim()
    val groups = directory.groups.values.filter { options.accepts(it) && it.displayName.contains(query, true) }
        .sortedBy { !it.system }
    val people = if (options.systemOnly) emptyList() else directory.people.filter { it.id !in hidden && it.name.contains(query, true) }
    val unavailableGroups = value.groups.filter { id -> directory.groups[id]?.let(options::accepts) != true }
    val unavailableUsers = value.users.filter { id -> options.systemOnly || id in hidden || directory.people.none { it.id == id } }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(filter, { filter = it }, stringResource(R.string.permission_filter), icon = R.drawable.ms_search)
            Text(stringResource(R.string.permission_counts, value.users.size, value.groups.size), Modifier.padding(vertical = 8.dp), style = type.bodySmall)
            LazyColumn {
                items(unavailableGroups) { id ->
                    MemberChoice(directory.groups[id]?.displayName ?: "#$id", stringResource(R.string.unavailable_choice), true, true) {
                        value = value.copy(groups = value.groups - id)
                    }
                }
                items(unavailableUsers) { id ->
                    MemberChoice("#$id", stringResource(R.string.unavailable_choice), true, true) {
                        value = value.copy(users = value.users - id)
                    }
                }
                if (groups.isEmpty() && people.isEmpty()) item { Text(stringResource(R.string.empty)) }
                items(groups, key = { "group:${it.id}" }) { group ->
                    val label = stringResource(if (group.system) R.string.group_role else R.string.mention_group)
                    MemberChoice(group.displayName, label, group.id in value.groups, true) {
                        value = options.toggle(value, group, directory)
                    }
                }
                items(people, key = { it.id }) { person ->
                    MemberChoice(person.name, "#${person.id}", person.id in value.users, true) {
                        value = options.toggle(value, person, directory)
                    }
                }
            }
        } }, confirmButton = {
            TextButton({ accept(value) }, enabled = value != previous && options.valid(value, directory)) {
                Text(stringResource(if (previous == null) R.string.done else R.string.channel_rule_review))
            }
        }, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
