package chat.zurill.android.workspace

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ChannelSuggestions(query: ChannelQuery, store: WorkspaceStore, state: Workspace, available: List<Channel>,
                                dismiss: () -> Unit, change: (Selection) -> Unit) {
    val channel = query.channel
    val preferences by store.preferences.state.collectAsStateWithLifecycle()
    val level = preferences.featureLevel
    val empty = LocalEmptyTopic.current
    val suggestions = store.searchSuggestions
    val data by suggestions.state.collectAsStateWithLifecycle()
    val source = channel?.let { SearchSource.Topics(it) }
    DisposableEffect(suggestions, source) {
        suggestions.show(source)
        onDispose { suggestions.show(null) }
    }
    val channels = remember(query, available) { if (channel == null) query.channels(available) else emptyList() }
    val order = channel?.let { state.topicOrder(it, preferences) }
    val ranked = remember(data, source, order) {
        if (data.source != source || order == null) emptyList() else data.topics.orderedBy(order)
    }
    val topics = remember(query, ranked, empty, level) { query.matchingTopics(ranked, empty, level) }
    BackHandler(onBack = dismiss)
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(if (channel == null) stringResource(R.string.link_channel_topic) else stringResource(R.string.link_topic_in, channel.name),
            Modifier.weight(1f), style = type.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (channel != null) TextButton({ change(query.complete(channel, level = level)) }) { Text(stringResource(R.string.channel_only)) }
        Tool(R.drawable.ms_close, stringResource(R.string.close), dismiss)
    }
    val problem = data.problem
    when {
        channel != null && (data.source != source || data.loading) -> LinearProgressIndicator(Modifier.fillMaxWidth())
        channel != null && problem != null -> Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            ProblemText(problem, Modifier.weight(1f))
            TextButton(suggestions::retry) { Text(stringResource(R.string.retry)) }
        }
        channels.isEmpty() && topics.isEmpty() -> Text(stringResource(R.string.no_suggestions),
            Modifier.padding(horizontal = 16.dp, vertical = 10.dp), style = type.bodySmall)
        else -> key(query) {
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = 164.dp)) {
                items(channels, key = Channel::id) { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Row(Modifier.weight(1f).heightIn(min = 48.dp).clickable { change(query.complete(row, level = level)) },
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Symbol(if (row.private) R.drawable.ms_lock_fill else R.drawable.ms_tag, Modifier.size(18.dp), palette.onSurfaceVariant)
                            Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, style = type.bodyLarge)
                        }
                        TextButton({ change(query.topics(row)) }) {
                            Text(stringResource(R.string.channel_topics))
                            Symbol(R.drawable.ms_chevron_right, Modifier.size(16.dp))
                        }
                    }
                }
                if (channel != null) items(topics, key = Topic::name) { row ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { change(query.complete(channel, row, level)) }
                        .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(row.name.ifEmpty { empty }, style = type.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }
}
