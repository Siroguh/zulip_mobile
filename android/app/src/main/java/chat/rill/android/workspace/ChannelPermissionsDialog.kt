package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val ChannelRule.label get() = when (this) {
    ChannelRule.Post -> R.string.channel_rule_post
    ChannelRule.CreateTopic -> R.string.channel_rule_create
    ChannelRule.Administer -> R.string.channel_rule_admin
    ChannelRule.Subscribe -> R.string.channel_rule_subscribe
    ChannelRule.Add -> R.string.channel_rule_add
    ChannelRule.Remove -> R.string.channel_rule_remove
    ChannelRule.Resolve -> R.string.channel_rule_resolve
    ChannelRule.MoveWithin -> R.string.channel_rule_move_within
    ChannelRule.MoveAcross -> R.string.channel_rule_move_across
    ChannelRule.DeleteOwn -> R.string.channel_rule_delete_own
    ChannelRule.DeleteAny -> R.string.channel_rule_delete_any
}

private val ChannelRule.hint get() = when (this) {
    ChannelRule.Post, ChannelRule.CreateTopic -> R.string.channel_rule_post_hint
    ChannelRule.Administer -> R.string.channel_rule_admin_hint
    ChannelRule.Add, ChannelRule.Subscribe -> R.string.channel_rule_access_hint
    ChannelRule.Remove -> R.string.channel_rule_remove_hint
    ChannelRule.Resolve, ChannelRule.DeleteOwn, ChannelRule.DeleteAny -> R.string.channel_rule_moderate_hint
    ChannelRule.MoveWithin, ChannelRule.MoveAcross -> R.string.channel_rule_move_hint
}

@Composable
private fun permissionLabels(directory: GroupDirectory): (GroupPermission, Boolean) -> String {
    val hidden = LocalMutedUsers.current
    val names = remember(directory, hidden) { directory.people.filterNot { it.id in hidden }.associate { it.id to it.name } }
    return { value, review ->
        val groups = value.groups.map { directory.groups[it]?.displayName ?: "#$it" }
        val people = value.users.map { id -> names[id]?.let { if (review) "$it (#$id)" else it } ?: "#$id" }
        (groups + people).joinToString(if (review) "\n" else ", ")
    }
}

@Composable
private fun PermissionHint(rule: ChannelRule, privateChannel: Boolean) {
    Text(stringResource(rule.hint), style = type.bodySmall)
    if (privateChannel && rule in listOf(ChannelRule.Add, ChannelRule.Subscribe)) {
        Text(stringResource(R.string.channel_rule_private_hint), color = palette.error)
    }
}

@Composable
internal fun InitialPermissionReview(input: NewChannel, grants: ChannelPermissionChoices) {
    val labels = permissionLabels(grants.directory)
    for ((rule, value) in input.permissions) {
        HorizontalDivider(color = palette.outlineVariant)
        Text(stringResource(rule.label), style = type.titleSmall)
        Text(labels(value, true))
        PermissionHint(rule, input.private)
    }
}

@Composable
internal fun InitialPermissionsDialog(panel: ChannelPanel.Create, channels: Channels) {
    val options = requireNotNull(panel.grants)
    val input = panel.input
    val labels = permissionLabels(options.directory)
    var pending by remember(panel) { mutableStateOf(input.permissions) }
    var selected by remember(panel) { mutableStateOf<ChannelRule?>(null) }
    val rule = selected
    if (rule != null) {
        val default = options.initial(rule)
        val current = pending[rule] ?: default ?: GroupPermission(emptySet(), emptySet())
        PermissionPicker(rule.label, options.editable.getValue(rule), current, options.choices(rule), { selected = null }) {
            pending = if (it == default) pending - rule else pending + (rule to it)
            selected = null
        }
        return
    }
    val valid = options.valid(input.copy(permissions = pending))
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.channel_permissions), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth()) {
            item {
                Text(stringResource(R.string.initial_permissions_hint), style = type.bodySmall)
                if (!valid) Text(stringResource(R.string.channel_rule_changed), color = palette.error)
                if (pending.isNotEmpty()) TextButton({ pending = emptyMap() }) { Text(stringResource(R.string.reset_channel_rules)) }
            }
            items(ChannelRule.entries.filter { it in options.editable || it in pending }, key = { it.name }) { item ->
                val value = pending[item] ?: options.initial(item)
                val summary = value?.let { labels(it, false) } ?: stringResource(R.string.organization_default)
                val protected = item == ChannelRule.CreateTopic && input.private && !input.sharedHistory
                if (protected || item !in options.editable) {
                    HorizontalDivider(color = palette.outlineVariant)
                    Text(stringResource(item.label), Modifier.padding(top = 10.dp), style = type.titleSmall)
                    Text(stringResource(if (protected) R.string.channel_rule_history_hint else R.string.unavailable_choice), style = type.bodySmall)
                } else GroupRow(stringResource(item.label), summary) { selected = item }
                if (item in pending) TextButton({ pending = pending - item }) { Text(stringResource(R.string.reset_channel_rule)) }
            }
        } }, confirmButton = { TextButton({ channels.selectPermissions(panel, pending) }, enabled = valid) { Text(stringResource(R.string.done)) } },
        dismissButton = { TextButton(channels::back) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun ChannelPermissionsDialog(panel: ChannelPanel.Permissions, state: ChannelState, channels: Channels) {
    val access = panel.access
    val labels = permissionLabels(access.directory)
    val channel = "#${access.info.channel.name}"
    val ready = !state.busy && state.problem == null
    var selected by remember(panel, ready) { mutableStateOf<ChannelRule?>(null) }
    var candidate by remember(selected) { mutableStateOf<GroupPermission?>(null) }
    var review by remember(selected) { mutableStateOf(false) }
    val rule = selected
    if (rule != null && ready) {
        val old = requireNotNull(access.info.permission(rule))
        val next = candidate ?: old
        if (!review) {
            PermissionPicker(rule.label, access.editable.getValue(rule), next, access.options.choices(rule),
                { selected = null }, previous = old) { candidate = it; review = true }
        } else {
            AlertDialog(onDismissRequest = { review = false }, containerColor = palette.surface,
                title = { Text(stringResource(rule.label), style = type.titleLarge) },
                text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(channel, style = type.titleMedium)
                    Text(stringResource(R.string.channel_rule_current), style = type.titleSmall)
                    Text(labels(old, true))
                    HorizontalDivider(color = palette.outlineVariant)
                    Text(stringResource(R.string.channel_rule_new), style = type.titleSmall)
                    Text(labels(next, true), color = palette.onSurface)
                    PermissionHint(rule, access.info.channel.private)
                } }, confirmButton = { TextButton({ selected = null; channels.changePermission(panel, rule, next) }, enabled = access.valid(rule, next)) {
                    Text(stringResource(R.string.save))
                } }, dismissButton = { TextButton({ review = false }) { Text(stringResource(R.string.back)) } })
        }
        return
    }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.channel_permissions), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Text(channel, style = type.titleMedium)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (ready && panel.changed) Text(stringResource(R.string.channel_rule_changed), color = palette.error)
            if (ready) panel.saved?.let { Text(stringResource(R.string.channel_rule_saved, stringResource(it.label))) }
            LazyColumn {
                item { Text(stringResource(R.string.channel_rules_hint), Modifier.padding(vertical = 10.dp), style = type.bodySmall) }
                items(access.rules, key = { it.name }) { item ->
                    val summary = labels(requireNotNull(access.info.permission(item)), false).ifBlank { stringResource(R.string.empty) }
                    if (item in access.editable && ready) GroupRow(stringResource(item.label), summary) { selected = item }
                    else {
                        HorizontalDivider(color = palette.outlineVariant)
                        Column(Modifier.padding(vertical = 10.dp)) {
                            Text(stringResource(item.label), style = type.titleSmall)
                            Text(summary, style = type.bodySmall)
                            if (item == ChannelRule.CreateTopic && !access.info.sharedHistory)
                                Text(stringResource(R.string.channel_rule_history_hint), style = type.bodySmall)
                        }
                    }
                }
                if (access.rules.isEmpty()) item { Text(stringResource(R.string.empty)) }
            }
        } }, confirmButton = { TextButton(channels::back) { Text(stringResource(R.string.back)) } },
        dismissButton = { TextButton(channels::permissions, enabled = !state.busy) { Text(stringResource(R.string.refresh)) } })
}
