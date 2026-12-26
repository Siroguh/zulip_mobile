package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

private val DiscoveryOrder.label get() = when (this) {
    DiscoveryOrder.Name -> R.string.channel_name
    DiscoveryOrder.Activity -> R.string.discovery_activity
    DiscoveryOrder.Subscribers -> R.string.discovery_subscribers
}

@Composable
internal fun DiscoveryControls(panel: ChannelPanel.Browse, folders: List<ChannelFolder>, filter: DiscoveryFilter,
                               enabled: Boolean, archived: () -> Unit, refresh: () -> Unit, apply: (DiscoveryFilter) -> Unit) {
    val focus = LocalFocusManager.current
    var editing by remember { mutableStateOf(false) }
    val choices = DiscoveryOrder.entries.filter(panel::supports)
    val active = filter != DiscoveryFilter()
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        if (active || folders.isNotEmpty() || choices.size > 1) {
            TextButton({ focus.clearFocus(); editing = true }, Modifier.weight(1f).heightIn(min = 48.dp),
                enabled = enabled, shape = control) {
                Text(stringResource(R.string.discovery_filters), style = type.labelLarge)
            }
        }
        TextButton(archived, Modifier.weight(1f).heightIn(min = 48.dp), enabled = enabled, shape = control) {
            Text(stringResource(R.string.archived_channels), style = type.labelLarge)
        }
        if (enabled) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), refresh)
    }
    if (active) {
        val folder = filter.folder?.let { choice ->
            if (choice.id == null) stringResource(R.string.no_folder)
            else folders.find { it.id == choice.id }?.name ?: stringResource(R.string.unavailable_folder)
        }
        Text(listOfNotNull(folder, stringResource(filter.order.label)).joinToString(" · "),
            style = type.labelMedium, color = palette.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
    if (!editing) return
    var input by remember { mutableStateOf(filter) }
    val folderId = input.folder?.id
    val valid = panel.supports(input.order) && (folderId == null || folders.any { it.id == folderId })
    AlertDialog(onDismissRequest = { editing = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.discovery_filters), style = type.titleLarge) },
        text = { LazyColumn {
            item {
                Text(stringResource(R.string.discovery_order), Modifier.semantics { heading() }, style = type.titleSmall)
                Column(Modifier.selectableGroup()) {
                    for (order in choices) RuleChoice(stringResource(order.label), input.order == order, true) {
                        input = input.copy(order = order)
                    }
                }
            }
            if (folders.isNotEmpty() || input.folder != null) {
                item {
                    Text(stringResource(R.string.channel_folders), Modifier.semantics { heading() }, style = type.titleSmall)
                    RuleChoice(stringResource(R.string.any_folder), input.folder == null, true) { input = input.copy(folder = null) }
                    RuleChoice(stringResource(R.string.no_folder), input.folder == RecentFolder(null), true) {
                        input = input.copy(folder = RecentFolder(null))
                    }
                }
                items(folders, key = { it.id }) { folder ->
                    RuleChoice(folder.name, folder.id == folderId, true) { input = input.copy(folder = RecentFolder(folder.id)) }
                }
            }
            if (input != DiscoveryFilter()) item {
                TextButton({ input = DiscoveryFilter() }) { Text(stringResource(R.string.reset_filters)) }
            }
        } },
        confirmButton = { TextButton({ editing = false; apply(input) }, enabled = enabled && valid) {
            Text(stringResource(R.string.apply_filters))
        } },
        dismissButton = { TextButton({ editing = false }) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun DiscoveryMetadata(info: ChannelInfo, folders: Map<Long, String>, order: DiscoveryOrder) {
    val folderId = info.folder
    val folder = when {
        folderId != null -> folders[folderId]?.let { stringResource(R.string.folder_label, it) }
            ?: stringResource(R.string.unavailable_folder)
        folders.isNotEmpty() -> stringResource(R.string.no_folder)
        else -> null
    }
    val activity = info.weeklyTraffic?.let { stringResource(R.string.discovery_weekly, it) }
        ?: if (order == DiscoveryOrder.Activity) stringResource(R.string.discovery_unknown_activity) else null
    val subscribers = info.subscriberCount?.let { stringResource(R.string.channel_subscriber_count, it) }
        ?: if (order == DiscoveryOrder.Subscribers) stringResource(R.string.discovery_unknown_subscribers) else null
    val labels = listOfNotNull(folder, activity, subscribers)
    if (labels.isNotEmpty()) Text(labels.joinToString(" · "), style = type.bodySmall, color = palette.onSurfaceVariant)
}
