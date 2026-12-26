package chat.zurill.android.account

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.android.workspace.LocalReading
import chat.zurill.android.workspace.MessageText
import chat.zurill.android.workspace.WidgetCard
import chat.zurill.core.*

@Composable
internal fun SpectatorScreen(client: SpectatorClient, exit: () -> Unit) {
    val scope = rememberCoroutineScope()
    val store = remember(client) { SpectatorStore(client, scope) }
    LifecycleStartEffect(store) {
        store.refresh()
        onStopOrDispose { store.clear() }
    }
    val state by store.state.collectAsState()
    fun back() = store.back(exit)
    BackHandler { back() }
    val channel = state.channel
    val topic = state.topic
    val title = when {
        channel == null -> stringResource(R.string.search_web_public)
        topic == null -> "#${channel.name}"
        else -> topic.ifEmpty { stringResource(R.string.no_topic) }
    }
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
            Column(Modifier.weight(1f)) {
                Text(title, Modifier.semantics { heading() }, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(client.origin, style = type.bodySmall, color = palette.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!state.loading) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), store::refresh)
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.spectator_read_only), style = type.labelMedium, color = palette.onSurfaceVariant)
                if (channel != null) Text(if (topic == null) stringResource(R.string.channel_topics) else "#${channel.name}",
                    style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            TextButton({ store.clear(); exit() }, shape = control) { Text(stringResource(R.string.sign_in)) }
        }
        HorizontalDivider(color = palette.outlineVariant)
        if (state.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
        val problem = state.problem
        if (problem != null) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (problem == Problem.Network || problem == Problem.RateLimit) ProblemText(problem)
                else Text(stringResource(R.string.spectator_unavailable), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    color = palette.error, style = type.bodyMedium)
                ActionButton(stringResource(R.string.retry), onClick = store::refresh)
            }
        } else if (state.page != null) {
            LocalReading { SpectatorMessages(requireNotNull(state.page), state.loading, store::older) }
        } else if (!state.loading) {
            LazyColumn(state = remember { LazyListState() }) {
                items(state.channels, key = { it.id }) { row -> SpectatorRow("#${row.name}") { store.open(row) } }
                items(state.topics, key = { it.lastMessageId }) { row ->
                    SpectatorRow(row.name.ifEmpty { stringResource(R.string.no_topic) }) { store.open(row) }
                }
                if (state.channels.isEmpty() && state.topics.isEmpty()) item {
                    Text(stringResource(R.string.empty), Modifier.padding(16.dp))
                }
            }
        }
    }
}

@Composable
private fun SpectatorRow(label: String, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).heightIn(min = 52.dp)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = type.titleMedium)
        Symbol(R.drawable.ms_chevron_right, color = palette.onSurfaceVariant)
    }
    HorizontalDivider(color = palette.outlineVariant)
}

@Composable
private fun SpectatorMessages(page: Page, loading: Boolean, older: () -> Unit) {
    LazyColumn(state = remember { LazyListState() }, reverseLayout = true) {
        items(page.messages.asReversed(), key = { it.id }) { message ->
            HorizontalDivider(color = palette.outlineVariant)
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(message.sender.name, style = type.titleSmall)
                Text(savedTime(message.timestamp), style = type.bodySmall, color = palette.onSurfaceVariant)
                val widget = message.widget
                if (widget != null) WidgetCard(widget) else {
                    // Keep the text of links that would otherwise appear only as an embed.
                    val body = remember(message) {
                        MessageBody(message.html, hidePreviews = true, actionAuthor = message.sender.takeIf { message.action }, hideImages = true)
                    }
                    SelectionContainer { MessageText(body, "") }
                }
            }
        }
        if (page.messages.isEmpty()) item { Text(stringResource(R.string.empty), Modifier.padding(16.dp)) }
        if (!page.oldest) item {
            Box(Modifier.padding(12.dp)) { ActionButton(stringResource(R.string.older), !loading, secondary = true, onClick = older) }
        } else if (page.historyLimited) item {
            Text(stringResource(R.string.history_limited), Modifier.padding(16.dp), style = type.bodySmall)
        }
    }
}
