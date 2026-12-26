package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val GuestSetting.label get() = when (this) {
    GuestSetting.Indicator -> R.string.guest_indicator
    GuestSetting.DirectWarning -> R.string.guest_warning
}

internal val OrganizationRule.label get() = when (this) {
    OrganizationRule.PublicChannel -> R.string.org_public
    OrganizationRule.PrivateChannel -> R.string.org_private
    OrganizationRule.WebChannel -> R.string.org_web
    OrganizationRule.AddSubscribers -> R.string.channel_rule_add
    OrganizationRule.TopicPolicy -> R.string.org_topics
    OrganizationRule.DeletePolicy -> R.string.org_delete_policy
    OrganizationRule.StartDirect -> R.string.org_start_direct
    OrganizationRule.Direct -> R.string.org_direct
    OrganizationRule.MentionMany -> R.string.org_mention
    OrganizationRule.MoveWithin -> R.string.channel_rule_move_within
    OrganizationRule.MoveAcross -> R.string.channel_rule_move_across
    OrganizationRule.Resolve -> R.string.channel_rule_resolve
    OrganizationRule.DeleteOwn -> R.string.channel_rule_delete_own
    OrganizationRule.DeleteAny -> R.string.channel_rule_delete_any
    OrganizationRule.Summarize -> R.string.org_summarize
    OrganizationRule.Invite -> R.string.org_invite
    OrganizationRule.InviteLink -> R.string.org_invite_link
    OrganizationRule.Directory -> R.string.org_directory
    OrganizationRule.CreateGroups -> R.string.org_create_groups
    OrganizationRule.ManageGroups -> R.string.org_manage_groups
    OrganizationRule.Emoji -> R.string.org_emoji
    OrganizationRule.Bots -> R.string.org_bots
    OrganizationRule.IncomingBots -> R.string.org_incoming_bots
    OrganizationRule.Billing -> R.string.org_billing
}

internal val OrganizationRule.hint get() = when (this) {
    OrganizationRule.Direct -> R.string.org_direct_hint
    OrganizationRule.StartDirect -> R.string.org_start_direct_hint
    OrganizationRule.WebChannel -> R.string.org_web_hint
    OrganizationRule.TopicPolicy, OrganizationRule.DeletePolicy -> R.string.org_policy_hint
    OrganizationRule.DeleteAny, OrganizationRule.DeleteOwn -> R.string.org_delete_hint
    OrganizationRule.MoveAcross, OrganizationRule.MoveWithin, OrganizationRule.Resolve -> R.string.org_move_hint
    OrganizationRule.MentionMany -> R.string.org_mention_hint
    OrganizationRule.Directory -> R.string.org_directory_hint
    OrganizationRule.ManageGroups -> R.string.org_manage_groups_hint
    OrganizationRule.Bots, OrganizationRule.IncomingBots -> R.string.org_bots_hint
    OrganizationRule.Billing -> R.string.org_billing_hint
    OrganizationRule.InviteLink -> R.string.org_invite_link_hint
    else -> null
}

private val OrganizationRule.section get() = when (this) {
    OrganizationRule.PublicChannel, OrganizationRule.PrivateChannel, OrganizationRule.WebChannel,
    OrganizationRule.AddSubscribers, OrganizationRule.TopicPolicy, OrganizationRule.DeletePolicy -> R.string.channels
    OrganizationRule.StartDirect, OrganizationRule.Direct, OrganizationRule.MentionMany, OrganizationRule.MoveWithin,
    OrganizationRule.MoveAcross, OrganizationRule.Resolve, OrganizationRule.DeleteOwn, OrganizationRule.DeleteAny,
    OrganizationRule.Summarize -> R.string.org_messages
    OrganizationRule.Invite, OrganizationRule.InviteLink, OrganizationRule.Directory, OrganizationRule.CreateGroups,
    OrganizationRule.ManageGroups -> R.string.org_people
    OrganizationRule.Emoji, OrganizationRule.Bots, OrganizationRule.IncomingBots -> R.string.org_customization
    OrganizationRule.Billing -> R.string.org_billing_section
}

@Composable
internal fun OrganizationPermissionsDialog(panel: OrganizationPermissionPanel, settings: OrganizationPermissions, organization: String) {
    val grants = panel.grants
    val ready = !panel.busy && grants != null
    var filter by remember { mutableStateOf("") }
    val list = key(filter.trim()) { rememberLazyListState() }
    var selection by remember(panel) { mutableStateOf<OrganizationRule?>(null) }
    var workplaceGroup by remember(panel) { mutableStateOf<UserGroup?>(null) }
    workplaceGroup?.let { group ->
        if (ready) {
            WorkplaceDialog(organization, grants.workplace, group, { workplaceGroup = null }) { settings.saveWorkplaceMember(panel, it) }
            return
        }
    }
    var editingWait by remember(panel) { mutableStateOf(false) }
    var guestSetting by remember(panel) { mutableStateOf<GuestSetting?>(null) }
    val guest = guestSetting
    if (guest != null && ready) {
        val enabled = grants.rules.guests.getValue(guest)
        val action = if (enabled) R.string.guest_disable else R.string.guest_enable
        AlertDialog(onDismissRequest = { guestSetting = null }, containerColor = palette.surface,
            title = { Text(stringResource(guest.label), style = type.titleLarge) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(if (guest == GuestSetting.Indicator) R.string.guest_indicator_hint else R.string.guest_warning_hint))
                Text(stringResource(R.string.org_permission_scope), style = type.bodySmall)
            } },
            confirmButton = { TextButton({ settings.toggleGuestSetting(panel, guest) }) { Text(stringResource(action)) } },
            dismissButton = { TextButton({ guestSetting = null }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val days = grants?.waitingDays
    val web = grants?.rules?.webAccess
    if (web != null && (panel.loadingWeb || ready && grants.webChannels != null)) {
        WebAccessDialog(organization, web.enabled, grants, settings::cancelWebAccess) { settings.saveWebAccess(panel) }
        return
    }
    if (editingWait && ready && days != null) {
        WaitingPeriodDialog(organization, days, { editingWait = false }) { settings.saveWaitingPeriod(panel, it) }
        return
    }
    val rule = selection
    if (rule != null && ready) {
        PermissionEditor(rule.label, organization, rule, grants.rules.values.getValue(rule), grants.choices, { selection = null }, {
            Text(stringResource(R.string.org_permission_scope), style = type.bodySmall)
            rule.hint?.let { Text(stringResource(it), style = type.bodySmall) }
            if (!grants.choices.editable.getValue(rule).everyone) Text(stringResource(R.string.org_excludes_guests), style = type.bodySmall)
        }) { settings.save(panel, rule, it) }
        return
    }
    AlertDialog(onDismissRequest = settings::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.organization_permissions), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(organization, style = type.titleMedium)
            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            panel.problem?.let { ProblemText(it) }
            if (panel.unconfirmed) Text(stringResource(R.string.fields_unconfirmed), color = palette.error)
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.saved?.let { Text(stringResource(R.string.channel_rule_saved, stringResource(it.label))) }
            if (panel.waitingSaved) Text(stringResource(R.string.channel_rule_saved, stringResource(R.string.waiting_period)))
            if (panel.webSaved) Text(stringResource(R.string.channel_rule_saved, stringResource(R.string.web_access)))
            if (panel.workplaceSaved) Text(stringResource(R.string.workplace_saved))
            panel.guestSaved?.let { Text(stringResource(R.string.channel_rule_saved, stringResource(it.label))) }
            if (grants != null) {
                val labels = permissionLabels(grants.choices.directory)
                val query = filter.trim()
                val rows = grants.rules.values.mapNotNull { (item, value) ->
                    if (item == OrganizationRule.WebChannel && web?.enabled != true) return@mapNotNull null
                    Triple(item, stringResource(item.label), labels(value, false).ifBlank { stringResource(R.string.empty) })
                }.filter { (_, title, names) -> title.contains(query, true) || names.contains(query, true) }.groupBy { it.first.section }
                val workplace = grants.rules.workplace?.let { labels(it, false).ifBlank { stringResource(R.string.empty) } }
                val workplaceLabel = stringResource(R.string.org_workplace)
                val workplaceGroups = grants.workplace.groups
                val showWorkplace = workplace != null && (workplaceLabel.contains(query, true) || workplace.contains(query, true) ||
                    stringResource(R.string.org_billing_section).contains(query, true) || workplaceGroups.any { it.name.contains(query, true) })
                val waitTitle = stringResource(R.string.waiting_period)
                val waitLabel = days?.let { waitingLabel(it) }
                val showWait = waitLabel != null && (waitTitle.contains(query, true) || waitLabel.contains(query, true) ||
                    stringResource(R.string.full_members).contains(query, true))
                val webTitle = stringResource(R.string.web_access)
                val showWeb = web != null && (webTitle.contains(query, true) || stringResource(R.string.org_web).contains(query, true))
                val guestRows = grants.rules.guests.keys.filter { stringResource(it.label).contains(query, true) }
                Field(filter, { filter = it }, stringResource(R.string.org_filter), icon = R.drawable.ms_search)
                LazyColumn(state = list) {
                    if (rows.isEmpty() && !showWorkplace && !showWait && !showWeb && guestRows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                    if (showWait) item(key = "waiting") {
                        GroupRow(waitTitle, waitLabel.orEmpty(), enabled = ready) { editingWait = true }
                    }
                    if (showWeb) item(key = "web") {
                        GroupRow(webTitle, stringResource(if (web.enabled) R.string.enabled else R.string.disabled), ready, settings::reviewWebAccess)
                    }
                    items(guestRows, key = { "guest:${it.name}" }) { setting ->
                        val on = grants.rules.guests.getValue(setting)
                        GroupRow(stringResource(setting.label), stringResource(if (on) R.string.enabled else R.string.disabled), ready) {
                            guestSetting = setting
                        }
                    }
                    for ((section, entries) in rows) {
                        item(key = section) { Text(stringResource(section), Modifier.padding(vertical = 10.dp), style = type.titleMedium) }
                        items(entries, key = { it.first.name }) { (item, label, summary) ->
                            if (item in grants.choices.editable && ready) GroupRow(label, summary) { selection = item }
                            else {
                                HorizontalDivider(color = palette.outlineVariant)
                                Column(Modifier.padding(vertical = 10.dp)) {
                                    Text(label, style = type.titleSmall)
                                    Text(summary, style = type.bodySmall)
                                    if (ready) Text(stringResource(if (item in grants.rules.planLocked) R.string.org_plan_locked
                                        else R.string.org_owner_only), color = palette.onSurfaceVariant, style = type.bodySmall)
                                }
                            }
                        }
                    }
                    if (showWorkplace) item {
                        HorizontalDivider(color = palette.outlineVariant)
                        Text(workplaceLabel, Modifier.padding(top = 10.dp), style = type.titleSmall)
                        Text(workplace.orEmpty(), style = type.bodySmall)
                        Text(stringResource(if (workplaceGroups.isEmpty()) R.string.org_workplace_hint else R.string.workplace_groups),
                            color = palette.onSurfaceVariant, style = type.bodySmall)
                    }
                    if (showWorkplace) items(workplaceGroups, key = { "workplace:${it.id}" }) { group ->
                        val editable = grants.workplace.allowed(group, true) || grants.workplace.allowed(group, false)
                        if (editable) GroupRow(group.name, stringResource(R.string.manage_members), ready) { workplaceGroup = group }
                        else Text(group.name, Modifier.padding(vertical = 8.dp), style = type.titleSmall)
                    }
                }
            }
        } }, confirmButton = { TextButton(settings::close) { Text(stringResource(R.string.back)) } },
        dismissButton = { TextButton(settings::refresh, enabled = !panel.busy) { Text(stringResource(R.string.refresh)) } })
}
