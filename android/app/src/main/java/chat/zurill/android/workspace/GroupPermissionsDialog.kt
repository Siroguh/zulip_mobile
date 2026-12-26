package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

internal val GroupRule.label get() = when (this) {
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
internal fun permissionLabels(directory: GroupDirectory): (GroupPermission, Boolean) -> String {
    val hidden = LocalMutedUsers.current
    val names = remember(directory, hidden) { directory.people.filterNot { it.id in hidden }.associate { it.id to it.name } }
    return { value, review ->
        val groups = value.groups.map { directory.groups[it]?.displayName ?: "#$it" }
        val people = value.users.map { id -> names[id]?.let { if (review) "$it (#$id)" else it } ?: "#$id" }
        (groups + people).joinToString(if (review) "\n" else ", ")
    }
}

@Composable
internal fun <R> PermissionEditor(title: Int, scope: String, rule: R, old: GroupPermission, choices: PermissionChoices<R>,
                                  close: () -> Unit, hint: @Composable () -> Unit, save: (GroupPermission) -> Unit) {
    val directory = remember(choices, rule) { choices.choices(rule) }
    val picker = remember(choices, rule, old) { PermissionPickerState(old) }
    if (!picker.review) {
        PermissionSelection(title, choices.editable.getValue(rule), picker, directory, close, old) { picker.review = true }
        return
    }
    val candidate = picker.value
    val labels = permissionLabels(choices.directory)
    AlertDialog(onDismissRequest = { picker.review = false }, containerColor = palette.surface,
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(scope, style = type.titleMedium)
            Text(stringResource(R.string.channel_rule_current), style = type.titleSmall)
            Text(labels(old, true).ifBlank { stringResource(R.string.empty) })
            HorizontalDivider(color = palette.outlineVariant)
            Text(stringResource(R.string.channel_rule_new), style = type.titleSmall)
            Text(labels(candidate, true), color = palette.onSurface)
            hint()
        } }, confirmButton = { TextButton({ close(); save(candidate) }, enabled = choices.valid(rule, candidate, old)) {
            Text(stringResource(R.string.save))
        } }, dismissButton = { TextButton({ picker.review = false }) { Text(stringResource(R.string.back)) } })
}

private class PermissionPickerState(initial: GroupPermission) {
    var review by mutableStateOf(false)
    var value by mutableStateOf(initial)
    var filter by mutableStateOf("")
        private set
    val list = LazyListState()
    fun search(text: String) {
        if (text.trim() != filter.trim()) list.requestScrollToItem(0)
        filter = text
    }
}

@Composable
internal fun PermissionPicker(title: Int, options: PermissionOptions, initial: GroupPermission, directory: GroupDirectory,
                             close: () -> Unit, accept: (GroupPermission) -> Unit) {
    val picker = remember(title, initial) { PermissionPickerState(initial) }
    PermissionSelection(title, options, picker, directory, close, null, accept)
}

@Composable
private fun PermissionSelection(title: Int, options: PermissionOptions, picker: PermissionPickerState, directory: GroupDirectory,
                                close: () -> Unit, previous: GroupPermission?, accept: (GroupPermission) -> Unit) {
    val filter = picker.filter
    val value = picker.value
    val hidden = LocalMutedUsers.current
    val choices = remember(directory, options, hidden) { PermissionList(directory, options, hidden) }
    val rows = remember(choices, filter.trim()) { choices.matching(filter) }
    val unavailableGroups = remember(directory, options, value.groups) {
        value.groups.filter { id -> directory.groups[id]?.let(options::accepts) != true }
    }
    val unavailableUsers = remember(choices, value.users) { choices.unavailableUsers(value) }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(title), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(filter, picker::search, stringResource(R.string.permission_filter), icon = R.drawable.ms_search) {
                if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { picker.search("") }
            }
            Text(stringResource(R.string.permission_counts, value.users.size, value.groups.size), Modifier.padding(vertical = 8.dp), style = type.bodySmall)
            LazyColumn(state = picker.list) {
                items(unavailableGroups) { id ->
                    MemberChoice(directory.groups[id]?.displayName ?: "#$id", stringResource(R.string.unavailable_choice), true, true) {
                        picker.value = picker.value.copy(groups = picker.value.groups - id)
                    }
                }
                items(unavailableUsers) { id ->
                    MemberChoice("#$id", stringResource(R.string.unavailable_choice), true, true) {
                        picker.value = picker.value.copy(users = picker.value.users - id)
                    }
                }
                if (rows.groups.isEmpty() && rows.people.isEmpty()) item { Text(stringResource(R.string.empty)) }
                items(rows.groups, key = { "group:${it.id}" }) { group ->
                    val label = stringResource(if (group.system) R.string.group_role else R.string.mention_group)
                    MemberChoice(group.displayName, label, group.id in value.groups, true) {
                        picker.value = options.toggle(picker.value, group, directory)
                    }
                }
                items(rows.people, key = { it.id }) { person ->
                    MemberChoice(person.displayName(), "#${person.id}", person.id in value.users, true) {
                        picker.value = options.toggle(picker.value, person, directory)
                    }
                }
            }
        } }, confirmButton = {
            TextButton({ accept(picker.value) }, enabled = value != previous && options.valid(value, directory)) {
                Text(stringResource(if (previous == null) R.string.done else R.string.channel_rule_review))
            }
        }, dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
