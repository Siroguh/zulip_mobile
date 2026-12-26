package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val Announcement.title get() = when (this) {
    Announcement.Channels -> R.string.notice_channels
    Announcement.Users -> R.string.notice_users
    Announcement.Updates -> R.string.notice_updates
}

private val Announcement.scope get() = when (this) {
    Announcement.Channels -> R.string.notice_channels_scope
    Announcement.Users -> R.string.notice_users_scope
    Announcement.Updates -> R.string.notice_updates_scope
}

@Composable
private fun AutomatedNotices.label(kind: Announcement): String {
    val id = destinations[kind] ?: return stringResource(R.string.disabled)
    return remember(this, kind) { current(kind) }?.let { "#${it.channel.name}" } ?: stringResource(R.string.moderation_unavailable, id)
}

@Composable
internal fun NoticesDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String) {
    val policy = panel.notices ?: return
    val ready = !panel.saving && !panel.loading
    val scroll = rememberScrollState()
    var picker by remember(panel.revision, ready) { mutableStateOf<Announcement?>(null) }
    var events by remember(panel.revision, ready) { mutableStateOf(false) }
    val kind = picker
    if (kind != null) {
        AnnouncementPicker(policy, kind, organization, { picker = null }) { next ->
            picker = null
            settings.changeAnnouncement(panel, kind, next)
        }
        return
    }
    val flag = policy.events
    if (events && flag != null) {
        val on = stringResource(R.string.enabled)
        val off = stringResource(R.string.disabled)
        NoticeReview(stringResource(R.string.notice_events), organization, if (flag) on else off, if (flag) off else on,
            if (flag) R.string.notice_events_off else R.string.notice_events_scope, { events = false }) {
            events = false
            settings.changeChannelEvents(panel)
        }
        return
    }
    AlertDialog(onDismissRequest = settings::closeNotices, containerColor = palette.surface,
        title = { Text(stringResource(R.string.automated_notices), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(organization, style = type.titleMedium)
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
            panel.failed?.let { ProblemText(it) }
            for (key in policy.destinations.keys) {
                HorizontalDivider(color = palette.outlineVariant)
                Column(Modifier.fillMaxWidth().clickable(ready) { picker = key }.heightIn(min = 56.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically)) {
                    Text(stringResource(key.title), style = type.titleSmall)
                    if (ready) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        remember(policy, key) { policy.current(key) }?.channel?.takeIf { it.private }?.let { ChannelSymbol(it) }
                        Text(policy.label(key), style = type.bodyMedium, color = palette.onSurfaceVariant)
                    }
                }
            }
            if (flag != null) {
                HorizontalDivider(color = palette.outlineVariant)
                Option(flag, R.string.notice_events, ready) { events = true }
                Text(stringResource(R.string.notice_events_scope), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        } }, confirmButton = { TextButton(settings::closeNotices, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun AnnouncementPicker(policy: AutomatedNotices, kind: Announcement, organization: String, close: () -> Unit,
                               save: (NoticeChannel?) -> Unit) {
    val title = stringResource(kind.title)
    val off = stringResource(R.string.disabled)
    val current = policy.label(kind)
    val id = policy.destinations[kind]
    var query by remember { mutableStateOf("") }
    var review by remember { mutableStateOf(false) }
    var choice by remember { mutableStateOf<NoticeChannel?>(null) }
    val list = key(query) { rememberLazyListState() }
    if (review) {
        val next = choice
        val warning = when {
            next == null -> R.string.notice_off
            next.webPublic -> R.string.notice_web
            next.channel.private -> R.string.notice_private
            else -> R.string.notice_public
        }
        NoticeReview(title, organization, current, next?.let { "#${it.channel.name}" } ?: off, warning, { review = false }, next) { save(next) }
        return
    }
    val rows = remember(policy, query) {
        val channels = policy.channels.orEmpty()
        val term = query.trim().removePrefix("#")
        if (term.isEmpty()) channels else channels.filter { it.channel.name.contains(term, true) }
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search) {
                if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
            }
            LazyColumn(Modifier.heightIn(max = 440.dp).selectableGroup(), state = list) {
                item {
                    Text(stringResource(R.string.moderation_current, current), style = type.titleMedium)
                    if (query.isBlank()) Text(stringResource(kind.scope), Modifier.padding(vertical = 10.dp), style = type.bodyMedium)
                }
                if (query.isBlank()) item { Destination(null, id == null, off) { choice = null; review = true } }
                if (rows.isEmpty()) item { Text(stringResource(R.string.no_matches)) }
                items(rows, key = { it.channel.id }) { row ->
                    Destination(row.channel, id == row.channel.id, "#${row.channel.name}", row.webPublic) { choice = row; review = true }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}

@Composable
private fun NoticeReview(title: String, organization: String, current: String, next: String, warning: Int,
                         cancel: () -> Unit, target: NoticeChannel? = null, save: () -> Unit) {
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(organization, style = type.titleMedium)
            Text(stringResource(R.string.default_transition, current, next), style = type.titleMedium)
            if (target != null) Text(stringResource(when {
                target.webPublic -> R.string.web_public_channel
                target.channel.private -> R.string.private_channel
                else -> R.string.public_channel
            }), style = type.titleSmall)
            Text(stringResource(warning), style = type.bodyMedium)
            Text(stringResource(R.string.notice_history), style = type.bodySmall, color = palette.onSurfaceVariant)
        } }, confirmButton = { TextButton(save) { Text(stringResource(R.string.save)) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}
