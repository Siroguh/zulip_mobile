package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private class SubscriberSearch {
    val list = LazyListState()
    var query by mutableStateOf("")
        private set
    fun search(value: String) {
        if (value.trim() != query.trim()) list.requestScrollToItem(0)
        query = value
    }
}

@Composable
internal fun ChannelDialog(channels: Channels, me: Person, organization: String, folders: List<ChannelFolder>, preferences: PreferenceState, alertsOnly: Boolean,
                           openFeed: (Channel) -> Unit) {
    val current by channels.state.collectAsStateWithLifecycle()
    val state = current ?: return
    val panel = state.panel
    val enabled = !state.busy
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { channels.forgetEmail() }
    // Keep discovery in place behind details, creation and the archived list.
    val browseQuery = remember(channels) { mutableStateOf("") }
    var filters by remember(channels) { mutableStateOf(DiscoveryFilter()) }
    val browseList = remember(channels, browseQuery.value.trim(), filters) { LazyListState() }
    if (panel is ChannelPanel.Permissions) {
        ChannelPermissionsDialog(panel, state, channels)
        return
    }
    if (panel is ChannelPanel.Create) {
        CreateChannelDialog(panel, state, channels, folders)
        return
    }
    if (panel is ChannelPanel.Edit) {
        EditChannel(panel, state, channels, folders)
        return
    }
    var archive by remember(panel) { mutableStateOf<Channel?>(null) }
    archive?.let { channel ->
        ArchiveConfirmation(channel, panel is ChannelPanel.Archived, { archive = null }) {
            archive = null
            channels.archive(channel)
        }
        return
    }
    var leaving by remember(panel) { mutableStateOf(false) }
    var code by remember(panel) { mutableStateOf(false) }
    if (code && panel is ChannelPanel.Details && panel.canSetCode) {
        ChannelCodeDialog(panel, { code = false }) { tag -> code = false; channels.changeCode(panel, tag) }
        return
    }
    var retention by remember(panel) { mutableStateOf(false) }
    if (retention && panel is ChannelPanel.Details && panel.canSetRetention) {
        RetentionEditor(requireNotNull(panel.info.retention), requireNotNull(panel.policy), enabled, state.problem,
            panel.info.channel, { retention = false }) { channels.changeRetention(panel, it) }
        return
    }
    var pushReview by remember(panel) { mutableStateOf(false) }
    if (pushReview && panel is ChannelPanel.Details) {
        val disabling = panel.info.defaultPush == true
        AlertDialog(onDismissRequest = { pushReview = false }, containerColor = palette.surface,
            title = { Text("#${panel.info.channel.name}", style = type.titleLarge) },
            text = { Text(stringResource(if (disabling) R.string.disable_default_push_note else R.string.enable_default_push_note)) },
            confirmButton = { TextButton({ pushReview = false; channels.changeDefaultPush(panel) }, enabled = enabled) {
                Text(stringResource(R.string.save))
            } }, dismissButton = { TextButton({ pushReview = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val adding = (panel as? ChannelPanel.Members)?.takeIf { it.adding }
    var selected by remember(adding?.details, adding?.people, adding?.canNotify) { mutableStateOf<Person?>(null) }
    val person = selected
    val title = when (panel) {
        is ChannelPanel.Loading -> "#${panel.channel.name}"
        is ChannelPanel.Options -> stringResource(if (alertsOnly) R.string.channel_alerts else R.string.channel_preferences)
        is ChannelPanel.Edit -> stringResource(R.string.edit_channel)
        is ChannelPanel.Email -> stringResource(R.string.channel_email)
        is ChannelPanel.Archived -> stringResource(R.string.archived_channels)
        is ChannelPanel.Browse -> stringResource(R.string.browse_channels)
        is ChannelPanel.Create -> stringResource(R.string.create_channel)
        is ChannelPanel.Created -> stringResource(R.string.channel_created)
        is ChannelPanel.Details -> "#${panel.info.channel.name}"
        is ChannelPanel.Members -> stringResource(when {
            panel.adding -> R.string.add_subscribers
            panel.selection != null -> R.string.channel_rule_remove
            else -> R.string.subscribers
        })
        is ChannelPanel.Permissions -> stringResource(R.string.channel_permissions)
    }
    // Both lists keep their position while the other list or a review is open.
    val searches = if (panel is ChannelPanel.Members) remember(panel.details.info.channel.id) {
        SubscriberSearch() to SubscriberSearch()
    } else null
    if (panel is ChannelPanel.Members) panel.removal?.let {
        RemovalReview(panel.details.info, it, enabled, channels)
        return
    }
    if (panel is ChannelPanel.Members && panel.adding) {
        val picker by channels.picker.state.collectAsStateWithLifecycle()
        picker?.let {
            MemberPickerDialog(channels.picker, it, if (it.groups) R.string.from_group else R.string.from_channel,
                stringResource(if (it.groups) R.string.subscribe_group_note else R.string.subscribe_channel_note, panel.details.info.channel.name),
                R.string.review_changes, channels::reviewSubscribers, reviewing = panel.review != null, subscribers = panel.subscribers)
        }
        panel.review?.let {
            BatchReview(panel.details.info, it, enabled, channels)
            return
        }
        if (picker != null) return
    }
    if (person != null && panel is ChannelPanel.Members && panel.adding) {
        SubscriberReview(person, panel.details.info, panel.adding, panel.canNotify, enabled, { selected = null }) { notify ->
            selected = null
            channels.changeMembership(person, notify)
        }
        return
    }
    if (leaving) {
        AlertDialog(onDismissRequest = { leaving = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.leave_channel), style = type.titleLarge) },
            text = { Text(stringResource(R.string.confirm_leave, title)) },
            confirmButton = { TextButton({ leaving = false; channels.changeMembership() }, enabled = enabled) {
                Text(stringResource(R.string.leave_channel), color = palette.error)
            } }, dismissButton = { TextButton({ leaving = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        properties = DialogProperties(securePolicy = if (panel is ChannelPanel.Email) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit),
        title = { Text(title, style = type.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            when (panel) {
                is ChannelPanel.Loading, is ChannelPanel.Edit, is ChannelPanel.Permissions -> Unit
                is ChannelPanel.Email -> ChannelEmailSettings(panel, channels, me.id, enabled, state.problem != null)
                is ChannelPanel.Options -> {
                    if (panel.changed) Text(stringResource(R.string.channel_options_changed), style = type.bodySmall, color = palette.error)
                    ChannelPreferences(panel, preferences, alertsOnly, enabled, channels::editOptions, channels::resetNotifications)
                }
                is ChannelPanel.Create -> Unit
                is ChannelPanel.Created -> Text(stringResource(R.string.created_without_joining, panel.channel.name))
                is ChannelPanel.Details -> Column(Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val info = panel.info
                    Text(stringResource(when {
                        info.webPublic -> R.string.web_public_channel
                        info.channel.private -> R.string.private_channel
                        else -> R.string.public_channel
                    }), style = type.titleSmall)
                    if (panel.changed) Text(stringResource(R.string.channel_settings_changed), color = palette.error)
                    panel.unsavedDescription?.takeIf { it.isNotBlank() }?.let {
                        Text(stringResource(R.string.channel_unsaved_description), style = type.titleSmall)
                        SelectionContainer { Text(it, style = type.bodyMedium) }
                        HorizontalDivider(color = palette.outlineVariant)
                    }
                    val body = remember(info.renderedDescription) { info.descriptionBody() }
                    if (body != null) SelectionContainer { MessageText(body, organization) }
                    else if (info.description.isNotBlank()) MarkdownReview(info.description, widgets = false, images = false)
                    info.subscriberCount?.let { Text(stringResource(R.string.channel_subscriber_count, it), style = type.bodySmall) }
                    folders.find { it.id == info.folder }?.let { Text(stringResource(R.string.folder_label, it.name), style = type.bodySmall) }
                    Text(stringResource(if (info.sharedHistory) R.string.shared_history else R.string.no_history), style = type.bodySmall)
                    if (panel.retentionChanged) Text(stringResource(R.string.retention_changed), color = palette.error)
                    info.retention?.let { value ->
                        RetentionRow(value, panel.policy, panel.canSetRetention, enabled) { retention = true }
                    }
                    if (panel.canSetPush) Option(info.defaultPush == true, R.string.default_push, enabled) { pushReview = true }
                    panel.code?.let { settings ->
                        if (panel.codeChanged) Text(stringResource(R.string.channel_code_changed), color = palette.error)
                        ChannelCodeRow(settings, info.codeTag.orEmpty(), panel.canSetCode, enabled) { code = true }
                    }
                    if (panel.joined || !info.channel.private) ActionButton(stringResource(R.string.channel_feed), enabled, secondary = true) {
                        openFeed(info.channel)
                    }
                    ActionButton(stringResource(R.string.subscribers), enabled, secondary = true) { channels.members() }
                    if (ChannelRule.entries.any { info.permission(it) != null }) {
                        ActionButton(stringResource(R.string.channel_permissions), enabled, secondary = true, onClick = channels::permissions)
                    }
                    if (panel.canEmail) {
                        ActionButton(stringResource(R.string.channel_email), enabled && state.problem == null, secondary = true, onClick = channels::email)
                    }
                    if (panel.administer && (panel.joined || preferences.featureLevel >= 349)) {
                        ActionButton(stringResource(R.string.edit_channel), enabled, secondary = true) { channels.editChannel(info) }
                    }
                    if (panel.joined && panel.administer) {
                        TextButton({ archive = info.channel }, enabled = enabled) {
                            Text(stringResource(R.string.archive_channel), color = palette.error)
                        }
                    }
                }
                is ChannelPanel.Browse, is ChannelPanel.Archived -> {
                    var query by if (panel is ChannelPanel.Browse) browseQuery else remember { mutableStateOf("") }
                    val list = if (panel is ChannelPanel.Browse) browseList else remember(query) { LazyListState() }
                    val available = if (panel is ChannelPanel.Browse) {
                        DiscoveryControls(panel, folders, filters, enabled, channels::archived, channels::browse) { filters = it }
                        remember(panel, filters) { panel.rows(filters) }
                    } else (panel as ChannelPanel.Archived).items
                    Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search) {
                        if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                    }
                    val searchableFolders = if (panel is ChannelPanel.Browse) folders else emptyList()
                    val folderNames = remember(searchableFolders) { searchableFolders.associate { it.id to it.name } }
                    val search = remember(available, query.trim(), searchableFolders) { ChannelSearch(available, query, searchableFolders) }
                    var completed by remember(search) { mutableStateOf<List<ChannelInfo>?>(null) }
                    val results = completed ?: search.rows
                    if (search.searching && completed == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        LaunchedEffect(search) {
                            completed = search.complete()
                            if (!list.isScrollInProgress && !list.canScrollBackward) list.requestScrollToItem(0)
                        }
                    } else if (enabled && results.isEmpty() && state.problem == null) {
                        Text(stringResource(R.string.no_matches))
                    }
                    RefreshList(Modifier.heightIn(max = 380.dp), list, !enabled,
                        { if (panel is ChannelPanel.Browse) channels.browse() else channels.archived() }) {
                        items(results, key = { it.channel.id }) { info ->
                            Column(Modifier.fillMaxWidth().clickable(enabled) {
                                if (panel is ChannelPanel.Archived) archive = info.channel else channels.details(info.channel, joined = false)
                            }
                                .heightIn(min = 48.dp).padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("#${info.channel.name}", style = type.titleSmall, color = palette.onSurface)
                                if (panel is ChannelPanel.Browse) DiscoveryMetadata(info, folderNames, filters.order)
                                MarkdownReview(info.description, info.renderedDescription, lines = 2, widgets = false)
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
                is ChannelPanel.Members -> {
                    val search = requireNotNull(searches).let { if (panel.adding) it.second else it.first }
                    val query = search.query
                    val selection = panel.selection
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("#${panel.details.info.channel.name}", Modifier.weight(1f), style = type.titleSmall)
                        if (!panel.adding && selection == null && enabled) {
                            Tool(R.drawable.ms_refresh, stringResource(R.string.refresh)) { channels.members() }
                        }
                    }
                    panel.receipt?.let { receipt ->
                        Text(if (!receipt.verified) stringResource(R.string.batch_unverified) else
                            stringResource(if (panel.adding) R.string.batch_confirmed else R.string.removal_confirmed,
                                receipt.confirmed.size, receipt.requested), style = type.bodyMedium)
                        receipt.notified?.let { sent -> Text(stringResource(if (sent) R.string.batch_notified else R.string.batch_silent), style = type.bodySmall) }
                    }
                    if (panel.refreshSubscribers && panel.receipt?.verified != false) {
                        Text(stringResource(R.string.refresh_removal_permissions), style = type.bodySmall)
                    } else if (selection != null) {
                        Text(stringResource(R.string.member_selection, selection.size), style = type.titleSmall)
                    } else if (panel.removable.isNotEmpty()) {
                        TextButton({ channels.selectRemovals(panel, emptySet()) }, enabled = enabled) {
                            Text(stringResource(R.string.channel_rule_remove))
                        }
                    }
                    if (panel.adding && panel.details.canAdd && panel.people.isNotEmpty()) FlowRow {
                        TextButton({ channels.browseMembers(false) }, enabled = enabled) { Text(stringResource(R.string.from_channel)) }
                        TextButton({ channels.browseMembers(true) }, enabled = enabled) { Text(stringResource(R.string.from_group)) }
                    }
                    Field(query, search::search, stringResource(R.string.find_subscriber), icon = R.drawable.ms_search) {
                        if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { search.search("") }
                    }
                    val results = remember(panel.people, panel.subscribers, query.trim(), selection != null, panel.removable) {
                        val rows = panel.matching(query)
                        if (selection == null) rows else rows.filter { it.id in panel.removable }
                    }
                    if (enabled && results.isEmpty() && panel.receipt == null) Text(stringResource(R.string.no_matches))
                    LazyColumn(Modifier.heightIn(max = 380.dp), state = search.list) {
                        items(results, key = { it.id }) { user ->
                            if (selection != null) {
                                val checked = user.id in selection
                                MemberChoice(user.displayName(), "#${user.id}", checked, enabled) {
                                    channels.selectRemovals(panel, if (checked) selection - user.id else selection + user.id)
                                }
                            } else Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                                val name = user.displayName()
                                Text(name, Modifier.weight(1f), style = type.bodyLarge)
                                Text("#${user.id}", style = type.bodySmall, color = palette.onSurfaceVariant)
                                if (panel.details.joined && user.id != me.id && (panel.adding || user.id in panel.removable)) Tool(
                                    if (panel.adding) R.drawable.ms_add else R.drawable.ms_close,
                                    stringResource(if (panel.adding) R.string.add_person else R.string.remove_person,
                                        stringResource(R.string.user_identity, name, user.id))
                                ) {
                                    if (enabled && panel.adding) selected = user
                                    else if (enabled) channels.reviewRemoval(panel, user)
                                }
                            }
                            HorizontalDivider(color = palette.outlineVariant)
                        }
                    }
                }
            }
        } }, confirmButton = {
            when (panel) {
                is ChannelPanel.Edit, is ChannelPanel.Email, is ChannelPanel.Archived, is ChannelPanel.Created, is ChannelPanel.Permissions -> Unit
                is ChannelPanel.Loading -> if (enabled) TextButton({
                    if (panel.options) channels.options(panel.channel) else channels.details(panel.channel, panel.joined)
                }) { Text(stringResource(R.string.retry)) }
                is ChannelPanel.Options -> TextButton(channels::saveOptions, enabled = enabled && panel.valid) {
                    Text(stringResource(R.string.save))
                }
                is ChannelPanel.Browse -> TextButton(channels::startCreation, enabled = enabled) {
                    Text(stringResource(R.string.create_channel))
                }
                is ChannelPanel.Create -> Unit
                is ChannelPanel.Details -> if (panel.joined) TextButton({ leaving = true }, enabled = enabled) {
                    Text(stringResource(R.string.leave_channel), color = palette.error)
                } else TextButton({ channels.changeMembership() }, enabled = enabled) { Text(stringResource(R.string.join_channel)) }
                is ChannelPanel.Members -> if (panel.selection != null) TextButton({ channels.reviewRemoval(panel) },
                    enabled = enabled && !panel.selection.isNullOrEmpty()) {
                    Text(stringResource(R.string.review_changes))
                } else if (panel.details.joined) TextButton({ channels.members(!panel.adding) }, enabled = enabled) {
                    Text(stringResource(if (panel.adding) R.string.subscribers else R.string.add_subscribers))
                }
            }
        }, dismissButton = { TextButton(channels::back) {
            Text(stringResource(when {
                panel is ChannelPanel.Options || panel is ChannelPanel.Members && panel.selection != null -> R.string.cancel
                panel is ChannelPanel.Archived || panel is ChannelPanel.Email -> R.string.back
                panel is ChannelPanel.Members || panel is ChannelPanel.Details && !panel.joined -> R.string.back
                else -> R.string.close
            }))
        } })
}

@Composable
private fun RemovalReview(info: ChannelInfo, review: SubscriberRemoval, enabled: Boolean, channels: Channels) {
    var notify by remember(review) { mutableStateOf(!review.overLimit) }
    val muted = LocalMutedUsers.current
    val valid = review.people.none { it.user.person.id in muted }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.channel_rule_remove), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!valid) ProblemText(Problem.DirectoryChanged)
            else LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("#${info.channel.name}", style = type.titleMedium)
                    Text(stringResource(when (info.access) {
                        ChannelAccess.Web -> R.string.web_public_channel
                        ChannelAccess.Private -> R.string.private_channel
                        ChannelAccess.Organization -> R.string.public_channel
                    }), style = type.titleSmall)
                    Text(stringResource(R.string.removal_note), style = type.bodyMedium)
                    if (info.channel.private) Text(stringResource(if (info.sharedHistory) R.string.shared_history else R.string.no_history),
                        style = type.bodySmall)
                }
                item {
                    when {
                        !review.canNotify -> Text(stringResource(R.string.batch_silent_legacy), style = type.bodySmall)
                        review.overLimit -> Text(stringResource(R.string.batch_limit, requireNotNull(review.limit)), style = type.bodySmall)
                        else -> Option(notify, R.string.notify_subscriber, enabled) { notify = it }
                    }
                }
                items(review.people, key = { it.user.person.id }) { row ->
                    Text(subscriberLabel(row.user), style = type.bodyMedium)
                    Text(stringResource(when (row.access) {
                        AfterRemoval.Web -> R.string.removal_web
                        AfterRemoval.Public -> R.string.removal_public
                        AfterRemoval.Guest -> R.string.removal_guest
                        AfterRemoval.Private -> R.string.loses_private_access
                        AfterRemoval.SeparateGrant -> R.string.removal_grant
                        AfterRemoval.Unknown -> R.string.removal_unknown
                    }), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
        } }, confirmButton = {
            TextButton({ channels.unsubscribe(review, notify.takeIf { review.canNotify }) }, enabled = enabled && valid) {
                Text(stringResource(R.string.batch_unsubscribe, review.people.size), color = palette.error)
            }
        }, dismissButton = { TextButton(channels::back, enabled = enabled) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun ChannelEmailSettings(panel: ChannelPanel.Email, channels: Channels, me: Long, enabled: Boolean, failed: Boolean) {
    val clipboard = LocalClipboard.current
    val options = panel.options
    fun update(next: ChannelEmailOptions) = channels.editEmail(panel, panel.sender, next)
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("#${panel.details.info.channel.name}", style = type.titleSmall)
        if (failed || panel.unavailable) {
            if (panel.unavailable) Text(stringResource(R.string.channel_email_unavailable))
            ActionButton(stringResource(R.string.retry), enabled) { channels.generateEmail(panel) }
            return@Column
        }
        if (!enabled && panel.senders.isEmpty() && panel.base == null) return@Column
        Text(stringResource(R.string.channel_email_note), style = type.bodySmall)
        Text(stringResource(R.string.channel_email_sender), style = type.titleSmall)
        RuleChoice(stringResource(R.string.channel_email_gateway), panel.sender == null, enabled && panel.senders.isNotEmpty()) {
            channels.editEmail(panel, null, options)
        }
        for (person in panel.senders) {
            val label = if (person.id == me) stringResource(R.string.you) else stringResource(R.string.user_identity, person.name, person.id)
            RuleChoice(label, panel.sender == person, enabled) { channels.editEmail(panel, person, options) }
        }
        HorizontalDivider(color = palette.outlineVariant)
        Option(options.showSender, R.string.channel_email_from, enabled) { update(options.copy(showSender = it)) }
        Option(options.includeFooter, R.string.channel_email_footer, enabled) { update(options.copy(includeFooter = it)) }
        Option(options.includeQuotes, R.string.channel_email_quotes, enabled) { update(options.copy(includeQuotes = it)) }
        Option(options.preferHtml, R.string.channel_email_html, enabled) { update(options.copy(preferHtml = it)) }
        TextButton({ channels.editEmail(panel, null, ChannelEmailOptions()) },
            enabled = enabled && (panel.sender != null || options != ChannelEmailOptions())) {
            Text(stringResource(R.string.channel_email_reset))
        }
        if (panel.changed) Text(stringResource(R.string.channel_email_changed), color = palette.error)
        val address = panel.address
        if (address == null) {
            ActionButton(stringResource(R.string.channel_email_generate), enabled) { channels.generateEmail(panel) }
        } else {
            Text(address, style = type.bodyMedium.copy(fontFamily = mono))
            ActionButton(stringResource(if (panel.copied) R.string.channel_email_copied else R.string.channel_email_copy), enabled) {
                channels.generateEmail(panel) { clipboard.copySensitive(it) }
            }
        }
    }
}

@Composable
private fun BatchReview(info: ChannelInfo, batch: SubscriberBatch, enabled: Boolean, channels: Channels) {
    var notify by remember(batch) { mutableStateOf(!batch.overLimit) }
    val muted = LocalMutedUsers.current
    val valid = batch.people.none { it.person.id in muted }
    AlertDialog(onDismissRequest = channels::back, containerColor = palette.surface,
        title = { Text(stringResource(R.string.add_subscribers), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (!valid) ProblemText(Problem.DirectoryChanged)
            else LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("#${info.channel.name}", style = type.titleMedium)
                    Text(stringResource(R.string.batch_source, batch.people.size, batch.source.name))
                }
                item {
                    Text(stringResource(when {
                        info.channel.private -> R.string.private_channel
                        info.webPublic -> R.string.web_public_channel
                        else -> R.string.public_channel
                    }), style = type.titleSmall)
                    Text(stringResource(if (info.sharedHistory) R.string.shared_history else R.string.no_history), style = type.bodySmall)
                }
                item {
                    when {
                        batch.automatic -> Text(stringResource(R.string.automatic_subscriber_notification), style = type.bodySmall)
                        batch.overLimit -> Text(stringResource(R.string.batch_limit, requireNotNull(batch.limit)), style = type.bodySmall)
                        else -> Option(notify, R.string.notify_subscriber, enabled) { notify = it }
                    }
                }
                items(batch.people, key = { it.person.id }) { Text(subscriberLabel(it), style = type.bodyMedium) }
            }
        } }, confirmButton = {
            TextButton({ channels.subscribe(batch, notify.takeUnless { batch.automatic }) }, enabled = enabled && valid) {
                Text(stringResource(R.string.batch_subscribe, batch.people.size))
            }
        }, dismissButton = { TextButton(channels::back, enabled = enabled) { Text(stringResource(R.string.back)) } })
}

@Composable
internal fun SubscriberReview(person: Person, info: ChannelInfo, adding: Boolean, canNotify: Boolean, enabled: Boolean,
                              cancel: () -> Unit, failure: Problem? = null, confirm: (Boolean?) -> Unit) {
    val action = stringResource(if (adding) R.string.add_subscriber else R.string.remove_subscriber)
    var notify by remember(person, info.channel, adding) { mutableStateOf(true) }
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(action, style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            failure?.let { ProblemText(it) }
            Text(stringResource(if (adding) R.string.add_to_channel else R.string.remove_from_channel,
                stringResource(R.string.user_identity, person.displayName(), person.id), info.channel.name))
            if (info.channel.private) Text(stringResource(when {
                !adding -> R.string.loses_private_access
                info.sharedHistory -> R.string.shared_history
                else -> R.string.no_history
            }), style = type.bodySmall)
            if (canNotify) Option(notify, R.string.notify_subscriber, enabled) { notify = it }
            else if (adding) Text(stringResource(R.string.automatic_subscriber_notification), style = type.bodySmall)
        } }, confirmButton = { TextButton({ confirm(notify.takeIf { canNotify }) }, enabled = enabled) {
            Text(action, color = if (adding) palette.primary else palette.error)
        } }, dismissButton = { TextButton(cancel, enabled = enabled) { Text(stringResource(R.string.cancel)) } })
}
