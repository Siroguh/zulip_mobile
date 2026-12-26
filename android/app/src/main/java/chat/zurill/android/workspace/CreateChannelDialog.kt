package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun CreateChannelDialog(panel: ChannelPanel.Create, state: ChannelState, channels: Channels, folders: List<ChannelFolder>) {
    val input = panel.input
    val choices = panel.choices
    val legacy = choices?.viaSubscription == true
    val requiresReview = legacy || input.review
    val enabled = !state.busy && panel.issue != CreationIssue.Unconfirmed
    val muted = LocalMutedUsers.current
    val selection = input.subscribers
    val valid = selection.valid(panel.directory, muted)
    val ready = enabled && panel.issue == null && valid && panel.validRules && choices?.valid(input) == true && (input.folder == null || folders.any { it.id == input.folder })
    var reviewed by remember(panel, valid) { mutableStateOf<ChannelState?>(null) }
    val review = reviewed != null
    var retention by remember(panel) { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var code by remember(panel) { mutableStateOf(false) }
    val languages = choices?.code
    if (code && languages != null) {
        var query by remember { mutableStateOf("") }
        CodeLanguageDialog(languages.sites, input.codeTag, channelCodeDefault(languages), enabled, query,
            { query = it }, { code = false }) { channels.edit(input.copy(codeTag = it)) }
        return
    }
    if (retention && choices?.retention != null) {
        RetentionEditor(input.retention, requireNotNull(choices.retention), enabled, null, null, { retention = false }) {
            channels.edit(input.copy(retention = it))
        }
        return
    }
    if (panel.editingRules) {
        InitialPermissionsDialog(panel, channels)
        return
    }
    if (panel.picking) {
        InitialSubscribersDialog(panel, state, channels)
        return
    }
    fun back() { if (review) reviewed = null else channels.back() }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (review) R.string.review_channel else R.string.create_channel), style = type.titleLarge) },
        text = {
            if (review) LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                item { Text("#${input.name.trim()}", style = type.titleMedium) }
                if (legacy) {
                    item { Text(stringResource(R.string.channel_subscription_review)) }
                    if (input.description.isNotEmpty()) item { Text(input.description) }
                    item { Text(stringResource(input.topics.label)) }
                    folders.find { it.id == input.folder }?.let { folder -> item { Text(folder.name) } }
                }
                item { Text(stringResource(input.access.label)) }
                if (input.access == ChannelAccess.Web) item { Text(stringResource(R.string.confirm_web_access, input.name.trim())) }
                if (input.private) item { Text(stringResource(if (input.sharedHistory) R.string.shared_history else R.string.no_history)) }
                if (input.defaultChannel) item { Text(stringResource(R.string.default_channels_note)) }
                if (input.defaultPush) item { Text(stringResource(R.string.enable_default_push_note)) }
                if (input.announce) item { Text(stringResource(R.string.announce_channel)) }
                if (input.permissions.isNotEmpty()) item {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) { InitialPermissionReview(input, requireNotNull(panel.grants)) }
                }
                if (input.codeTag.isNotEmpty()) item { Text(stringResource(R.string.channel_code_summary, input.codeTag)) }
                if (input.retention != MessageRetention.Inherit) item {
                    Text(stringResource(R.string.retention_after, retentionLabel(input.retention, choices?.retention)))
                    if (input.retention is MessageRetention.Days) Text(stringResource(R.string.retention_note), style = type.bodySmall)
                }
                item { Text(stringResource(R.string.initial_subscribers, selection.count), style = type.titleSmall) }
                if (selection.count >= 50) item { Text(stringResource(R.string.large_audience, selection.count), color = palette.error) }
                item { Text(stringResource(when {
                    selection.includeMe -> R.string.including_you
                    input.private -> R.string.private_without_me
                    else -> R.string.without_me
                })) }
                items(selection.others) { Text(initialSubscriberLabel(it, panel.copied)) }
            } else Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                state.problem?.let { ProblemText(it) }
                if (panel.issue == CreationIssue.Unconfirmed) {
                    Text(stringResource(R.string.channel_creation_unconfirmed, input.name.trim()), color = palette.error)
                    return@Column
                }
                if (input.private && !input.sharedHistory && ChannelRule.CreateTopic in input.permissions)
                    Text(stringResource(R.string.channel_rule_protected_conflict), color = palette.error)
                else if (panel.changed || !panel.validRules) Text(stringResource(R.string.channel_rule_changed), color = palette.error)
                if (choices == null) {
                    if (enabled && state.problem == null) Text(stringResource(R.string.channel_creation_unavailable))
                } else if (choices.access.isEmpty()) Text(stringResource(R.string.cannot_create_channel))
                else {
                    if (legacy) Text(stringResource(R.string.channel_subscription_note), style = type.bodySmall)
                    Field(input.name, { channels.edit(input.copy(name = it)) }, stringResource(R.string.channel_name), enabled = enabled)
                    if (panel.issue == CreationIssue.NameTaken) Text(stringResource(R.string.channel_name_taken), color = palette.error)
                    if (input.nameLength > choices.nameLimit) LengthError(choices.nameLimit)
                    Field(input.description, { channels.edit(input.copy(description = it)) }, stringResource(R.string.channel_description),
                        maxLines = if (legacy) 1 else 5, enabled = enabled)
                    if (input.descriptionLength > choices.descriptionLimit) LengthError(choices.descriptionLimit)
                    Text(stringResource(R.string.channel_description_tip), style = type.bodySmall)
                    DraftPreview(input.description, widgets = false, images = false)
                    if (choices.folders) FolderPicker(folders, input.folder, enabled) { channels.edit(input.copy(folder = it)) }
                    if (input.folder != null && folders.none { it.id == input.folder })
                        Text(stringResource(R.string.choose_another_folder), color = palette.error, style = type.bodySmall)
                    SelectSetting(R.string.channel_access, input.access, choices.access, enabled,
                        { stringResource(it.label) }) { channels.edit(input.withAccess(it)) }
                    if (input.access !in choices.access) Text(stringResource(R.string.choose_channel_access), color = palette.error)
                    if (!legacy) ActionButton(stringResource(R.string.initial_subscribers, selection.count), enabled && input.access in choices.access, secondary = true,
                        onClick = channels::pickSubscribers)
                    if (!valid) Text(stringResource(R.string.subscribers_changed), color = palette.error)
                    else if (!selection.includeMe) Text(stringResource(R.string.without_me), style = type.bodySmall)
                    if (choices.permissionRules) ActionButton(stringResource(R.string.channel_permissions), enabled, secondary = true,
                        onClick = channels::initialPermissions)
                    if (input.permissions.isNotEmpty()) {
                        Text(input.permissions.keys.map { stringResource(it.label) }.joinToString(), style = type.bodySmall)
                        if (!panel.validRules) TextButton({ channels.edit(input.copy(permissions = emptyMap())) }, enabled = enabled) {
                            Text(stringResource(R.string.reset_channel_rules))
                        }
                    }
                    if (choices.topics || input.topics != TopicPolicy.Inherit) {
                        SelectSetting(R.string.channel_topics, input.topics, choices.topicChoices, enabled, { stringResource(it.label) }) {
                            channels.edit(input.copy(topics = it))
                        }
                        if (!choices.topics) Text(stringResource(R.string.reset_channel_topics), color = palette.error)
                    }
                    if (input.private) Option(input.sharedHistory, R.string.shared_history, enabled) { channels.edit(input.copy(sharedHistory = it)) }
                    else {
                        if (panel.announcementChanged) Text(stringResource(R.string.notice_changed), style = type.bodySmall, color = palette.error)
                        if (choices.announcementChannel != null) {
                            Option(input.announce, R.string.announce_channel, enabled) { channels.edit(input.copy(announce = it)) }
                        }
                        if (choices.defaults || input.defaultChannel) {
                            Option(input.defaultChannel, R.string.default_for_new_members, enabled) { channels.edit(input.copy(defaultChannel = it)) }
                            if (!choices.defaults) Text(stringResource(R.string.clear_default_channel), color = palette.error)
                        }
                    }
                    if (choices.defaultPush || input.defaultPush) {
                        Option(input.defaultPush, R.string.default_push, enabled) { channels.edit(input.copy(defaultPush = it)) }
                        if (!choices.defaultPush) Text(stringResource(R.string.clear_default_push), color = palette.error)
                    }
                    if (languages != null) ChannelCodeRow(languages, input.codeTag, true, enabled) { code = true }
                    if (input.codeTag.isNotEmpty() && languages?.supports(input.codeTag) != true) {
                        Text(stringResource(R.string.channel_code_changed), color = palette.error)
                        TextButton({ channels.edit(input.copy(codeTag = "")) }, enabled = enabled) { Text(stringResource(R.string.organization_default)) }
                    }
                    if (choices.retention != null) RetentionRow(input.retention, choices.retention, true, enabled) {
                        retention = true
                    } else if (input.retention != MessageRetention.Inherit) {
                        Text(stringResource(R.string.retention_changed), color = palette.error)
                        TextButton({ channels.edit(input.copy(retention = MessageRetention.Inherit)) }, enabled = enabled) {
                            Text(stringResource(R.string.reset_retention))
                        }
                    }
                }
            }
        }, confirmButton = {
            val focus = LocalFocusManager.current
            val needsReview = requiresReview && !review
            if (panel.issue == CreationIssue.Unconfirmed) Unit
            else if (choices == null && state.problem != null) TextButton(channels::loadChoices) { Text(stringResource(R.string.retry)) }
            else if (!choices?.access.isNullOrEmpty()) TextButton({
                focus.clearFocus()
                val current = channels.state.value?.takeIf { it == state }
                if (needsReview) reviewed = current
                else {
                    val confirmed = if (requiresReview) reviewed else current
                    reviewed = null
                    if (confirmed != null) channels.create(confirmed)
                }
            }, enabled = ready) { Text(stringResource(if (needsReview) R.string.review_channel else R.string.create_channel)) }
        }, dismissButton = {
            TextButton(::back, enabled = !panel.submitting) { Text(stringResource(if (review || panel.issue == CreationIssue.Unconfirmed) R.string.back else R.string.cancel)) }
        })
}

@Composable
internal fun subscriberLabel(user: ChannelSubscriber): String {
    val identity = stringResource(R.string.user_identity, user.person.name, user.person.id)
    return user.role.label?.let { "$identity · ${stringResource(it)}" } ?: identity
}

@Composable
private fun initialSubscriberLabel(row: ChannelSubscriber, copied: Map<Long, MemberSource>): String {
    val source = copied[row.person.id] ?: return subscriberLabel(row)
    return stringResource(R.string.initial_subscriber_from, subscriberLabel(row), source.name)
}

@Composable
private fun InitialSubscribersDialog(panel: ChannelPanel.Create, state: ChannelState, channels: Channels) {
    val draft = requireNotNull(panel.subscriberDraft)
    val selection = draft.selection
    var query by remember { mutableStateOf("") }
    var selectedOnly by remember { mutableStateOf(false) }
    val list = rememberLazyListState()
    LaunchedEffect(query, selectedOnly) { list.scrollToItem(0) }
    val picker by channels.picker.state.collectAsStateWithLifecycle()
    picker?.let {
        MemberPickerDialog(channels.picker, it, if (it.groups) R.string.from_group else R.string.from_channel,
            stringResource(if (it.groups) R.string.initial_from_group_note else R.string.initial_from_channel_note),
            R.string.use_selection, channels::includeInitialSubscribers, subscribers = panel.subscribers)
        return
    }
    val muted = LocalMutedUsers.current
    val selected = remember(selection) { selection.others.associateBy { it.person.id } }
    val ready = !state.busy && state.problem == null && panel.input.access in panel.choices?.access.orEmpty()
    val valid = remember(selection, panel.directory, muted) { selection.valid(panel.directory, muted) }
    val subset = selected.keys.takeIf { selectedOnly }
    val rows = remember(panel.subscribers, subset, muted, query.trim()) {
        panel.subscribers.matchingSubscribers(query, muted, subset)
    }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.initial_subscribers, selection.count), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth(), state = list) {
            if (state.busy) item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            state.problem?.let { item { ProblemText(it) } }
            if (!ready) {
                if (!state.busy && state.problem == null) item { Text(stringResource(R.string.choose_channel_access)) }
                return@LazyColumn
            }
            item {
                Option(selection.includeMe, R.string.subscribe_me, true) { channels.editSubscribers(selection.copy(includeMe = it)) }
                if (selection.count == 0) Text(stringResource(R.string.need_subscriber), color = palette.error)
                else if (!valid) {
                    Text(stringResource(R.string.subscribers_changed), color = palette.error)
                    TextButton({ channels.editSubscribers(selection.copy(others = selection.others.filter {
                        it.person.id !in muted && panel.directory[it.person.id] == it
                    })) }) { Text(stringResource(R.string.remove_unavailable)) }
                }
                TextButton({ channels.browseInitialSubscribers(false) }) { Text(stringResource(R.string.from_channel)) }
                TextButton({ channels.browseInitialSubscribers(true) }) { Text(stringResource(R.string.from_group)) }
                Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    Field(query, { query = it }, stringResource(R.string.find_subscriber), Modifier.weight(1f), icon = R.drawable.ms_search)
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
                Option(selectedOnly, R.string.selected_only, true) { selectedOnly = it }
                if (rows.isEmpty()) Text(stringResource(R.string.no_matches))
            }
            items(rows, key = { it.person.id }) { row ->
                HorizontalDivider(color = palette.outlineVariant)
                Option(row.person.id in selected, initialSubscriberLabel(row, draft.copied), true) { add ->
                    val remaining = selection.others.filterNot { it.person.id == row.person.id }
                    channels.editSubscribers(selection.copy(others = if (add) remaining + row else remaining))
                }
            }
        } }, confirmButton = {
            if (state.problem != null) TextButton(channels::loadChoices) { Text(stringResource(R.string.retry)) }
            else TextButton({ channels.selectSubscribers(selection) }, enabled = ready && valid) { Text(stringResource(R.string.done)) }
        }, dismissButton = { TextButton(channels::back) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun LengthError(limit: Int) {
    Text(stringResource(R.string.topic_too_long, limit), style = type.bodySmall, color = palette.error)
}
