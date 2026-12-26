package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun FindConversations(store: WorkspaceStore, initial: () -> String = { "" }) {
    val empty = LocalEmptyTopic.current
    AssistChip(onClick = {
        store.interaction()
        store.conversationSearch.search(initial(), empty)
    }, label = { Text(stringResource(R.string.find_conversations), style = type.labelMedium) },
        leadingIcon = { Symbol(R.drawable.ms_search, Modifier.size(16.dp)) })
}

@Composable
internal fun ConversationSearchDialog(search: ConversationSearch) {
    val panel by search.state.collectAsStateWithLifecycle()
    val results = panel ?: return
    val empty = LocalEmptyTopic.current
    val focus = remember(search) { FocusRequester() }
    val list = rememberLazyListState()
    var input by remember(search) { mutableStateOf(TextFieldValue(results.query, TextRange(results.query.length))) }
    fun change(next: TextFieldValue) {
        if (search.state.value == null) return
        if (input.text != next.text) {
            search.search(next.text, empty)
            list.requestScrollToItem(0)
        }
        input = next
    }
    Dialog(search::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), search::close)
                    Text(stringResource(R.string.find_conversations), Modifier.semantics { heading() }, style = type.titleMedium)
                }
                Field(input, ::change, stringResource(R.string.find_conversations_hint),
                    Modifier.padding(horizontal = 16.dp).fillMaxWidth().focusRequester(focus),
                    keyboard = KeyboardOptions(imeAction = ImeAction.Done), maxLines = 1, icon = R.drawable.ms_search) {
                    if (input.text.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) {
                        change(TextFieldValue())
                        focus.requestFocus()
                    }
                }
                LaunchedEffect(focus) { focus.requestFocus() }
                Spacer(Modifier.height(8.dp))
                if (results.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                else HorizontalDivider(color = palette.outlineVariant)
                LazyColumn(Modifier.fillMaxWidth().weight(1f), state = list) {
                    val count = results.channels.size + results.directs.size + results.topics.size
                    item {
                        val status = when {
                            results.query.isBlank() -> stringResource(R.string.find_conversations_help)
                            results.waiting -> stringResource(R.string.find_conversations_waiting)
                            results.loading -> stringResource(R.string.find_conversations_loading)
                            count == 0 && results.problem == null && results.remaining == 0 -> stringResource(R.string.no_matches)
                            results.limited -> stringResource(R.string.find_conversations_limit)
                            else -> stringResource(R.string.find_conversations_count, count)
                        }
                        Text(status, Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                            style = type.bodySmall, color = palette.onSurfaceVariant)
                    }
                    results.problem?.let { problem -> item {
                        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            ProblemText(problem, Modifier.weight(1f))
                            TextButton(search::retry, enabled = !results.loading) { Text(stringResource(R.string.retry)) }
                        }
                    } }
                    if (results.remaining > 0) item {
                        TextButton(search::more, Modifier.padding(horizontal = 8.dp), enabled = !results.loading) {
                            Text(stringResource(R.string.find_conversations_more, results.remaining))
                        }
                    }
                    if (results.channels.isNotEmpty()) section(R.string.channels)
                    items(results.channels, key = { "channel:${it.id}" }) { channel ->
                        DestinationRow({ ChannelSymbol(channel) }, channel.name) { search.choose(channel) }
                    }
                    if (results.directs.isNotEmpty()) section(R.string.direct_messages)
                    items(results.directs, key = { it.key }) { chat ->
                        DestinationRow({ Symbol(if (chat.people.size > 1) R.drawable.ms_group else R.drawable.ms_chat_bubble) },
                            chat.displayTitle(), chat.people.joinToString { "#${it.id}" }) { search.choose(chat) }
                    }
                    if (results.topics.isNotEmpty()) section(R.string.channel_topics)
                    items(results.topics, key = { it.key }) { thread ->
                        DestinationRow({ ChannelSymbol(thread.channel) }, thread.displayTitle(), "#${thread.channel.name}") {
                            search.choose(thread)
                        }
                    }
                }
            }
        }
    }
}

private fun LazyListScope.section(label: Int) = item(key = label) {
    Text(stringResource(label), Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        color = palette.primary, style = type.titleSmall)
}

@Composable
private fun DestinationRow(icon: @Composable () -> Unit, title: String, detail: String? = null, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = open).heightIn(min = 52.dp)
        .padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        icon()
        Column(Modifier.weight(1f)) {
            Text(title, style = type.bodyLarge)
            if (detail != null) Text(detail, style = type.bodySmall, color = palette.onSurfaceVariant)
        }
    }
    HorizontalDivider(Modifier.padding(start = 44.dp), color = palette.outlineVariant)
}
