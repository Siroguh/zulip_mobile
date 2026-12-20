package chat.rill.android.workspace

import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

internal val TopicVisibility.label get() = when (this) {
    TopicVisibility.Followed -> R.string.followed
    TopicVisibility.Muted -> R.string.muted
    TopicVisibility.Unmuted -> R.string.unmuted
    TopicVisibility.Default -> R.string.default_topic
}

@Composable
internal fun TopicChoices(chat: Conversation.Thread, state: Workspace, level: Int, choose: (TopicVisibility) -> Unit) {
    if (chat.topic.isEmpty() && level < 334) return
    val current = state.policies[chat.key] ?: TopicVisibility.Default
    val enabled = state.changing == null && !state.markingRange && chat.key !in state.topicMoves
    val options = listOf(TopicVisibility.Followed to R.string.follow_topic, TopicVisibility.Muted to R.string.mute_topic,
        TopicVisibility.Unmuted to R.string.unmute_topic, TopicVisibility.Default to R.string.default_topic)
    for ((value, label) in options) if (value != current && value.supported(level)) {
        DropdownMenuItem(text = { Text(stringResource(label)) }, enabled = enabled, onClick = { choose(value) })
    }
}

@Composable
internal fun TopicOptions(chat: Conversation.Thread, state: Workspace, level: Int, dispatch: (Action) -> Unit,
                          anchor: Long?, menu: Boolean, show: (Boolean) -> Unit,
                          range: (@Composable (close: () -> Unit) -> Unit)? = null) {
    val configurable = level >= 134 && (chat.topic.isNotEmpty() || level >= 334) && state.subscriptions[chat.channel.id]?.channel == chat.channel
    val before = state.topicSettings.entries[chat.key]
    val connections = topicConnections(chat, state, menu)
    Box {
        Tool(R.drawable.ms_more_vert, stringResource(R.string.topic_options, chat.displayTitle())) { show(true) }
        DropdownMenu(menu, { show(false) }, containerColor = palette.surface) {
            CopyLinkItem(Screen.Thread(chat), anchor) { show(false) }
            if (connections != null) DropdownMenuItem(text = { Text(stringResource(R.string.view_links)) },
                onClick = { show(false); connections() })
            if (configurable) TopicChoices(chat, state, level) { value ->
                show(false)
                dispatch(Action.SetVisibility(value, chat, before))
            }
            if (menu) range?.invoke { show(false) }
        }
    }
}

@Composable
internal fun ConfiguredTopics(browser: TopicBrowser, state: Workspace, level: Int, dispatch: (Action) -> Unit) {
    val empty = LocalEmptyTopic.current
    val rows = remember(browser, state.topicSettings, state.subscriptions, empty) {
        browser.rows(state.topicSettings, state.subscriptions, empty)
    }
    val choices = listOf(null) + TopicVisibility.entries.filter { it != TopicVisibility.Default && it.supported(level) }
    val list = rememberLazyListState()
    LaunchedEffect(browser) { list.scrollToItem(0) }
    fun update(next: TopicBrowser?) = dispatch(Action.BrowseTopics(next))
    AlertDialog(onDismissRequest = { update(null) }, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.configured_topics), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            Field(browser.query, { update(browser.copy(query = it)) }, stringResource(R.string.find_configured_topics), icon = R.drawable.ms_search)
            FlowRow {
                TopicChoice(browser.filter, choices, { it?.label ?: R.string.any_topic_status }) { update(browser.copy(filter = it)) }
                TopicChoice(browser.byChannel, listOf(false, true), { if (it) R.string.sort_channel else R.string.sort_changed }) {
                    update(browser.copy(byChannel = it))
                }
            }
            if (state.changing != null) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.topicFailure?.let { ProblemText(it) }
            if (rows.isEmpty()) Text(stringResource(if (browser.query.isBlank() && browser.filter == null) R.string.no_configured_topics
                else R.string.no_matches), style = type.bodyMedium)
            LazyColumn(Modifier.weight(1f, fill = false), state = list) {
                items(rows, key = { it.key }) { row ->
                    val sub = state.subscriptions.getValue(row.channel)
                    val chat = Conversation.Thread(sub.channel, row.name)
                    var menu by remember(chat, row) { mutableStateOf(false) }
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).combinedClickable(enabled = state.changing == null, onClickLabel = stringResource(R.string.open_link),
                            onLongClickLabel = stringResource(R.string.topic_actions), onLongClick = { menu = true }, onClick = { dispatch(Action.Open(chat)) })
                            .heightIn(min = 56.dp).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(destinationLabel(chat), style = type.titleSmall, color = palette.onSurface, maxLines = 3, overflow = TextOverflow.Ellipsis)
                            val labels = listOfNotNull(stringResource(row.visibility.label),
                                if (sub.options.muted) stringResource(R.string.in_muted_channel) else null,
                                row.updated?.let { timeLabel(it, full = true) })
                            Text(labels.joinToString(" · "), style = type.bodySmall, color = palette.onSurfaceVariant)
                        }
                        TopicOptions(chat, state, level, dispatch, null, menu, { menu = it })
                    }
                }
            }
        } }, confirmButton = { TextButton({ update(null) }) { Text(stringResource(R.string.back)) } })
}
