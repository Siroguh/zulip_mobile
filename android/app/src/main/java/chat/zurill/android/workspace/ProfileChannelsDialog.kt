package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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
internal fun ProfileChannelsDialog(panel: ProfileChannelPanel, subscriptions: ProfileSubscriptions, open: (Channel) -> Unit) {
    var filter by remember(panel.person) { mutableStateOf("") }
    val list = rememberLazyListState()
    LaunchedEffect(filter) { list.scrollToItem(0) }
    panel.review?.let { row ->
        SubscriberReview(panel.person, row.info, !row.subscribed, panel.canNotify, panel.ready,
            subscriptions::back, panel.failed, subscriptions::confirm)
        return
    }
    val results = remember(panel.rows, filter) {
        val name = filter.trim().removePrefix("#")
        panel.rows.filter { it.info.channel.name.contains(name, true) }.groupBy { it.subscribed }
    }
    AlertDialog(onDismissRequest = subscriptions::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.profile_channels), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth(), state = list) {
            item {
                Text(stringResource(R.string.user_identity, panel.person.displayName(), panel.person.id), style = type.titleSmall)
                Text(stringResource(R.string.visible_channels), style = type.bodySmall, color = palette.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                if (panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.problem?.let {
                    ProblemText(it)
                    TextButton(subscriptions::reload) { Text(stringResource(R.string.retry)) }
                }
                if (panel.changed) Text(stringResource(R.string.user_changed))
                if (panel.unsupported) Text(stringResource(R.string.subscriptions_unavailable, if (panel.bot) 458 else 440))
                if (panel.reviewExpired) Text(stringResource(R.string.subscription_changed), color = palette.error)
                panel.failed?.let { ProblemText(it) }
            }
            if (panel.problem != null || panel.changed || panel.unsupported) return@LazyColumn
            item { Field(filter, { filter = it }, stringResource(R.string.filter_channels), icon = R.drawable.ms_search) }
            if (panel.ready && results.isEmpty()) item {
                Text(stringResource(if (filter.isBlank()) R.string.empty else R.string.no_matches), Modifier.padding(top = 12.dp))
            }
            for ((subscribed, rows) in results) {
                item { Text(stringResource(if (subscribed) R.string.subscribed_to else R.string.available_channels),
                    Modifier.padding(vertical = 12.dp), style = type.labelMedium) }
                items(rows, key = { it.info.channel.id }) { row ->
                    val channel = row.info.channel
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).clickable(panel.ready, role = Role.Button) { open(channel) }
                            .heightIn(min = 52.dp).padding(vertical = 8.dp), verticalArrangement = Arrangement.Center) {
                            Text("#${channel.name}", style = type.titleSmall)
                            if (channel.private || row.info.webPublic) Text(stringResource(if (channel.private)
                                R.string.private_channel else R.string.web_public_channel), style = type.bodySmall)
                        }
                        if (row.editable && panel.ready) Tool(if (subscribed) R.drawable.ms_close else R.drawable.ms_add,
                            stringResource(if (subscribed) R.string.unsubscribe_from else R.string.subscribe_to, channel.name)) {
                            subscriptions.review(row)
                        }
                    }
                }
            }
        } }, confirmButton = { TextButton(subscriptions::back) { Text(stringResource(R.string.back)) } })
}
