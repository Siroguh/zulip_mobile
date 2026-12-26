package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ModerationDialog(panel: OrganizationPanel, settings: OrganizationSettings, organization: String) {
    val policy = panel.moderation ?: return
    val channels = policy.channels ?: return
    val ready = !panel.loading && !panel.saving
    var query by remember { mutableStateOf("") }
    var review by remember(panel.revision, ready) { mutableStateOf(false) }
    var choice by remember(panel.revision, ready) { mutableStateOf<Channel?>(null) }
    val title = stringResource(R.string.moderation_requests)
    val off = stringResource(R.string.disabled)
    val current = policy.channelId?.let { id ->
        remember(policy) { policy.current }?.let { "#${it.name}" } ?: stringResource(R.string.moderation_unavailable, id)
    } ?: off
    val list = key(query, panel.revision) { rememberLazyListState() }
    if (review) {
        val next = choice
        AlertDialog(onDismissRequest = { review = false }, containerColor = palette.surface,
            title = { Text(title, style = type.titleLarge) },
            text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(R.string.default_transition, current, next?.let { "#${it.name}" } ?: off), style = type.titleMedium)
                Text(if (next == null) stringResource(R.string.moderation_disable_review)
                    else stringResource(R.string.moderation_review, next.name), style = type.bodyMedium)
                Text(stringResource(R.string.moderation_history), style = type.bodySmall, color = palette.onSurfaceVariant)
            } }, confirmButton = {
                TextButton({ review = false; query = ""; settings.changeModeration(panel, next) }, enabled = ready) { Text(stringResource(R.string.save)) }
            }, dismissButton = { TextButton({ review = false }) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val rows = remember(query, channels) {
        val term = query.trim().removePrefix("#")
        if (term.isEmpty()) channels else channels.filter { it.name.contains(term, ignoreCase = true) }
    }
    AlertDialog(onDismissRequest = settings::closeModeration, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(title, style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (channels.size > 1 || query.isNotEmpty()) {
                Field(query, { query = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search, enabled = ready) {
                    if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                }
            }
            LazyColumn(Modifier.heightIn(max = 440.dp).selectableGroup(), state = list) {
                item {
                    if (panel.changed) Text(stringResource(R.string.organization_changed), color = palette.error)
                    panel.failed?.let { ProblemText(it) }
                    if (ready) Text(stringResource(R.string.moderation_current, current), style = type.titleMedium)
                    if (query.isBlank()) Text(stringResource(R.string.moderation_scope), Modifier.padding(vertical = 10.dp), style = type.bodyMedium)
                }
                if (ready && query.isBlank()) item {
                    Destination(null, policy.channelId == null, off) { choice = null; review = true }
                }
                if (ready && rows.isEmpty()) item {
                    Text(stringResource(if (channels.isEmpty()) R.string.moderation_empty else R.string.no_matches), style = type.bodyMedium)
                }
                if (ready) items(rows, key = { it.id }) { channel ->
                    Destination(channel, channel.id == policy.channelId, "#${channel.name}") { choice = channel; review = true }
                }
            }
        } }, confirmButton = { TextButton(settings::closeModeration, enabled = !panel.saving) { Text(stringResource(R.string.back)) } })
}

@Composable
internal fun Destination(channel: Channel?, selected: Boolean, label: String, webPublic: Boolean = false, choose: () -> Unit) {
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().selectable(selected, role = Role.RadioButton) { if (!selected) choose() }.heightIn(min = 52.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        RadioButton(selected, onClick = null)
        if (channel?.private == true) ChannelSymbol(channel)
        Column {
            Text(label, style = type.bodyLarge)
            if (webPublic) Text(stringResource(R.string.web_public_channel), style = type.bodySmall, color = palette.onSurfaceVariant)
        }
    }
}
