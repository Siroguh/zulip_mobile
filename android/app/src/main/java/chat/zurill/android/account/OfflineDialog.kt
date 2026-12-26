package chat.zurill.android.account

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.android.workspace.*
import chat.zurill.core.*
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OfflineSettings(history: OfflineHistory, replies: OfflineReplies, account: String, demo: Boolean, close: () -> Unit) {
    val state by history.state.collectAsStateWithLifecycle()
    val older by history.older.collectAsStateWithLifecycle()
    var size by remember(history, state.size) { mutableStateOf(state.size ?: OfflineSize.Small) }
    var reading by remember { mutableStateOf(false) }
    val copy = state.copy
    if (reading && copy != null) {
        OfflineDialog(copy, replies, account, history) { reading = false }
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.offline_messages), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(account, style = type.titleSmall)
            Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.offline_demo else R.string.offline_scope))
            SelectSetting(R.string.offline_size, size, OfflineSize.entries, !state.busy,
                { stringResource(R.string.offline_size_option, it.limit) }) { size = it }
            Text(stringResource(R.string.offline_limits), style = type.bodySmall)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (copy != null) {
                Text(pluralStringResource(R.plurals.offline_count, copy.rows.size, copy.rows.size, savedTime(copy.savedAt)), style = type.bodySmall)
                if (copy.olderCount > 0) {
                    Text(pluralStringResource(R.plurals.offline_older_summary, copy.olderCount, copy.olderCount), style = type.bodySmall)
                    Text(stringResource(if (history.keepsEarlier) R.string.offline_older_refresh else R.string.offline_older_replace), style = type.bodySmall)
                }
                if (older.refreshFailed && !state.busy) Text(stringResource(R.string.offline_older_failed), style = type.bodySmall, color = palette.error)
                ActionButton(stringResource(R.string.read_offline), copy.rows.isNotEmpty()) { reading = true }
            }
            val action = when (state.size) {
                null -> R.string.save_offline
                size -> R.string.refresh_copy
                else -> R.string.update_copy
            }
            ActionButton(stringResource(action), !state.busy, secondary = copy != null) { history.enable(size) }
            if (state.enabled) TextButton({ reading = false; history.remove() }) {
                Text(stringResource(R.string.remove_copy), color = palette.error)
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.back)) } })
}

internal fun savedTime(seconds: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(seconds * 1000))

@Composable
internal fun OfflineDialog(copy: OfflineCopy, replies: OfflineReplies?, account: String, history: OfflineHistory? = null,
                           files: OfflineFiles? = history?.files, organization: String = history?.organization.orEmpty(),
                           close: () -> Unit) {
    key(files) {
        val media = remember(copy, organization) { files?.let { OfflineMedia(copy, it, organization) } }
        LocalReading { OfflineReader(copy, replies, account, history, media, close) }
    }
}

@Composable
internal fun OfflineSummary(row: OfflineRow, query: String = "") {
    SummaryText(row.widget?.summaryRuns() ?: row.summary, lines = 2, prefix = stringResource(R.string.preview, row.sender, ""),
        color = palette.onSurfaceVariant, query = query)
}

@Composable
internal fun OfflineBody(row: OfflineRow, query: String = "") {
    val widget = row.widget
    when {
        widget != null -> WidgetCard(widget)
        row.blocks.isEmpty() -> SelectionContainer { Text(highlight(row.text, query), style = messageType.bodyLarge) }
        else -> CompositionLocalProvider(LocalMessageQuery provides query) {
            SelectionContainer { key(row.blocks) { BodyBlocks(row.blocks, "") } }
        }
    }
}

@Composable
private fun OfflineReader(copy: OfflineCopy, replies: OfflineReplies?, account: String, history: OfflineHistory?,
                          media: OfflineMedia?, close: () -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var editing by remember(selected) { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var unreadOnly by remember { mutableStateOf(false) }
    var filesOnly by remember { mutableStateOf(false) }
    val saved = media?.saved.orEmpty()
    val hasFiles = saved.isNotEmpty()
    LaunchedEffect(hasFiles) { if (!hasFiles) filesOnly = false }
    val search = remember(copy) { OfflineSearch(copy) }
    val results = remember(search, query, unreadOnly, filesOnly) { search.find(query, unreadOnly, filesOnly) }
    val thread = results.find { it.latest.key == selected }
    val filtered = unreadOnly || filesOnly || query.isNotBlank()
    val list = rememberLazyListState()
    LaunchedEffect(query, unreadOnly, filesOnly) { list.scrollToItem(0) }
    var expired by remember(copy) { mutableStateOf(!copy.available(System.currentTimeMillis() / 1000)) }
    LaunchedEffect(copy) {
        while (copy.available(System.currentTimeMillis() / 1000)) {
            delay(((copy.savedAt + OfflineCopy.lifetime) * 1000 - System.currentTimeMillis()).coerceIn(1, 60_000))
        }
        expired = true
    }
    fun back() {
        if (thread == null || expired) close() else if (editing) editing = false else selected = null
    }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                val focus = LocalFocusManager.current
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
                    Text(if (expired || thread == null) stringResource(R.string.offline_messages) else thread.latest.title,
                        style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(account, style = type.titleSmall)
                    Text(if (expired) stringResource(R.string.offline_expired) else stringResource(R.string.offline_summary, savedTime(copy.savedAt)),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (!expired && thread == null) {
                        Field(query, { query = it }, stringResource(R.string.search_copy), icon = R.drawable.ms_search) {
                            if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            val colors = FilterChipDefaults.filterChipColors(selectedContainerColor = palette.primary,
                                selectedLabelColor = palette.onPrimary)
                            FilterChip(unreadOnly, { unreadOnly = !unreadOnly },
                                label = { Text(stringResource(R.string.offline_unread_filter)) }, shape = control, colors = colors)
                            if (hasFiles) FilterChip(filesOnly, { filesOnly = !filesOnly }, shape = control, colors = colors,
                                label = { Text(stringResource(R.string.offline_files, saved.size)) })
                        }
                    }
                }
                if (expired) return@Column
                if (thread == null) {
                    LazyColumn(state = list) {
                        if (results.isEmpty()) item { Text(stringResource(R.string.no_matches), Modifier.padding(16.dp)) }
                        items(results, key = { it.latest.key }) { result ->
                            val row = result.latest
                            HorizontalDivider(color = palette.outlineVariant)
                            Column(Modifier.fillMaxWidth().clickable { focus.clearFocus(); selected = row.key }.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(highlight(row.title, query), style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                OfflineSummary(row, query)
                                val names = row.files.filter { it.saved != null || query.isNotBlank() && it.name.contains(query.trim(), true) }
                                if (names.isNotEmpty()) Text(highlight(names.joinToString { it.name }, query),
                                    style = type.labelMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                } else key(selected) {
                    val key = thread.latest.key
                    val canReply = replies != null && key in copy.destinations
                    val text = if (canReply) {
                        val reply = remember(replies, key) { requireNotNull(replies).text(key) }
                        reply.collectAsStateWithLifecycle("").value
                    } else ""
                    var match by remember { mutableLongStateOf(thread.latest.id) }
                    val position = thread.matches.indexOfFirst { thread.messages[it].id == match }.takeIf { it >= 0 } ?: thread.matches.lastIndex
                    val index = thread.matches[position]
                    fun step(delta: Int) {
                        val next = (position + delta + thread.matches.size) % thread.matches.size
                        match = thread.messages[thread.matches[next]].id
                    }
                    val messages = rememberLazyListState(index)
                    if (editing && canReply && replies != null) {
                        OfflineEditor(text, replies, onEdit = { replies.edit(copy, key, it) }, done = ::back)
                    } else {
                        if (filtered) {
                            LaunchedEffect(index) { messages.scrollToItem(index) }
                            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.offline_match, position + 1, thread.matches.size),
                                    Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite }, style = type.labelLarge)
                                if (thread.matches.size > 1) {
                                    Tool(R.drawable.ms_arrow_upward, stringResource(R.string.offline_previous)) { step(-1) }
                                    Tool(R.drawable.ms_arrow_downward, stringResource(R.string.offline_next)) { step(1) }
                                }
                            }
                        }
                        if (history != null && key in copy.destinations) OlderControls(history, copy, key, messages, filtered)
                        LazyColumn(Modifier.weight(1f), state = messages) {
                            itemsIndexed(thread.messages, key = { _, row -> row.id }) { item, row ->
                                HorizontalDivider(color = palette.outlineVariant)
                                val current = filtered && index == item
                                val background = if (current) palette.secondary.copy(alpha = .09f) else palette.surface
                                Column(Modifier.fillMaxWidth().background(background).semantics { if (current) this.selected = true }
                                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(highlight(row.sender, query), style = type.titleSmall)
                                    Text(if (row.unread) stringResource(R.string.offline_unread, savedTime(row.timestamp)) else savedTime(row.timestamp),
                                        style = type.bodySmall, color = palette.onSurfaceVariant)
                                    OfflineBody(row, query)
                                    if (media != null && row.files.isNotEmpty()) OfflineFileActions(media, row, history)
                                }
                            }
                        }
                        HorizontalDivider(color = palette.outlineVariant)
                        Box(Modifier.fillMaxWidth().padding(12.dp)) {
                            if (canReply) ActionButton(stringResource(if (text.isEmpty()) R.string.offline_reply else R.string.offline_edit),
                                secondary = true) { editing = true }
                            else Text(stringResource(if (key in copy.destinations) R.string.offline_storage_error else R.string.offline_legacy),
                                style = type.bodySmall, color = palette.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OlderControls(history: OfflineHistory, copy: OfflineCopy, key: String, list: LazyListState, filtered: Boolean) {
    val state by history.older.collectAsStateWithLifecycle()
    val current by history.state.collectAsStateWithLifecycle()
    if (!state.connected || state.boundary == OlderEnd.Oldest) return
    val page = state.pages[key]
    val error = state.failure?.takeIf { it.first == key }?.second ?: current.problem
    val remaining = OfflineCopy.olderLimit - copy.olderCount
    val saved = remember(copy, key) { copy.rows.take(copy.olderCount).count { it.key == key } }
    var removing by remember(copy, key) { mutableStateOf(false) }
    val canRemove = !current.busy && current.problem == null && state.loading == null
    if (removing && saved > 0) {
        val title = copy.rows.first { it.key == key }.title
        AlertDialog(onDismissRequest = { removing = false }, containerColor = palette.surface,
            title = { Text(stringResource(R.string.offline_remove_title), style = type.titleLarge) },
            text = { Text(pluralStringResource(R.plurals.offline_remove_detail, saved, saved, title)) },
            confirmButton = { TextButton({ removing = false; history.removeOlder(copy, key) }, enabled = canRemove) {
                Text(stringResource(R.string.offline_remove), color = palette.error)
            } },
            dismissButton = { TextButton({ removing = false }) { Text(stringResource(R.string.cancel)) } })
    }
    var requested by remember { mutableStateOf(false) }
    LaunchedEffect(page, error, state.loading) {
        if (state.loading == key) return@LaunchedEffect
        if (requested && !filtered && page != null && page.added > 0 && error == null) list.scrollToItem(0)
        requested = false
    }
    val end = when {
        remaining == 0 || page?.end == OlderEnd.Full -> R.string.offline_older_full
        state.boundary == OlderEnd.Restricted || page?.end == OlderEnd.Restricted -> R.string.history_limited
        page?.end == OlderEnd.Oldest -> R.string.offline_older_done
        else -> null
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
        .semantics { liveRegion = LiveRegionMode.Polite }, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (state.loading == key) {
            Text(stringResource(R.string.offline_older_busy), style = type.bodySmall)
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            if (saved > 0) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.offline_older_saved, saved), Modifier.weight(1f), style = type.bodySmall)
                TextButton({ removing = true }, enabled = canRemove) { Text(stringResource(R.string.offline_remove)) }
            }
            if (state.removalFailed == key) Text(stringResource(R.string.offline_remove_failed), style = type.bodySmall, color = palette.error)
            if (error != null) ProblemText(error)
            else if (end == null && (saved == 0 || page?.added == 0))
                Text(if (page == null) pluralStringResource(R.plurals.offline_older_explain, remaining, remaining)
                    else stringResource(R.string.offline_older_none), style = type.bodySmall, color = palette.onSurfaceVariant)
            if (page == null && saved == 0 && end == null && !history.keepsEarlier)
                Text(stringResource(R.string.offline_older_replace), style = type.bodySmall, color = palette.onSurfaceVariant)
            if (end != null) Text(stringResource(end), style = type.bodySmall, color = palette.onSurfaceVariant)
            else if (current.problem == null) TextButton({ requested = true; history.saveOlder(copy, key) },
                Modifier.fillMaxWidth(), enabled = !current.busy && state.loading == null) {
                Text(stringResource(when {
                    error != null -> R.string.retry
                    page?.added == 0 -> R.string.offline_older_more
                    else -> R.string.offline_older
                }))
            }
        }
    }
}

@Composable
private fun OfflineEditor(text: String, replies: OfflineReplies, onEdit: (String) -> Unit, done: () -> Unit) {
    val focus = remember { FocusRequester() }
    val failed by replies.failed.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { focus.requestFocus() }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Field(text, onEdit, stringResource(R.string.offline_reply), Modifier.focusRequester(focus), maxLines = 6,
            textStyle = messageType.bodyLarge)
        DraftPreview(text)
        Text(stringResource(R.string.offline_draft_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
        if (failed) {
            Text(stringResource(R.string.draft_save_failed), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = palette.error)
            ActionButton(stringResource(R.string.retry), onClick = replies::retry)
        } else ActionButton(stringResource(R.string.done), onClick = done)
    }
}

@Composable
private fun highlight(text: String, query: String): AnnotatedString {
    val background = palette.secondary.copy(alpha = .24f)
    return remember(text, query, background) {
        buildAnnotatedString {
            append(text)
            val term = query.trim()
            if (term.isEmpty()) return@buildAnnotatedString
            val style = SpanStyle(background = background)
            var start = text.indexOf(term, ignoreCase = true)
            while (start >= 0) {
                addStyle(style, start, start + term.length)
                start = text.indexOf(term, start + term.length, ignoreCase = true)
            }
        }
    }
}
