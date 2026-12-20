package chat.rill.android.account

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
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.android.workspace.SelectSetting
import chat.rill.core.*
import kotlinx.coroutines.delay
import java.text.DateFormat
import java.util.Date

@Composable
internal fun OfflineSettings(history: OfflineHistory, account: String, demo: Boolean, close: () -> Unit) {
    val state by history.state.collectAsStateWithLifecycle()
    var size by remember(history, state.size) { mutableStateOf(state.size ?: OfflineSize.Small) }
    var reading by remember { mutableStateOf(false) }
    val copy = state.copy
    if (reading && copy != null) {
        OfflineDialog(copy, account) { reading = false }
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.offline_messages), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(account, style = type.titleSmall)
            Text(stringResource(if (demo) R.string.offline_demo else R.string.offline_scope))
            SelectSetting(R.string.offline_size, size, OfflineSize.entries, !state.busy,
                { stringResource(R.string.offline_size_option, it.limit) }) { size = it }
            Text(stringResource(R.string.offline_limits), style = type.bodySmall)
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            state.problem?.let { ProblemText(it) }
            if (copy != null) {
                Text(stringResource(R.string.offline_count, copy.rows.size, savedTime(copy.savedAt)), style = type.bodySmall)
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

private fun savedTime(seconds: Long) = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(seconds * 1000))

@Composable
internal fun OfflineDialog(copy: OfflineCopy, account: String, close: () -> Unit) {
    var selected by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    val groups = remember(copy) { copy.rows.asReversed().groupBy { it.key } }
    val thread = groups[selected]
    val list = rememberLazyListState()
    var expired by remember(copy) { mutableStateOf(!copy.available(System.currentTimeMillis() / 1000)) }
    LaunchedEffect(copy) {
        while (copy.available(System.currentTimeMillis() / 1000)) {
            delay(((copy.savedAt + OfflineCopy.lifetime) * 1000 - System.currentTimeMillis()).coerceIn(1, 60_000))
        }
        expired = true
    }
    fun back() { if (thread == null || expired) close() else selected = null }
    Dialog(::back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                val focus = LocalFocusManager.current
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
                    Text(if (expired || thread == null) stringResource(R.string.offline_messages) else thread.first().title,
                        style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(account, style = type.titleSmall)
                    Text(if (expired) stringResource(R.string.offline_expired) else stringResource(R.string.offline_read_only, savedTime(copy.savedAt)),
                        style = type.bodySmall, color = palette.onSurfaceVariant)
                    if (!expired && thread == null) Field(query, { query = it }, stringResource(R.string.search_copy), icon = R.drawable.ms_search) {
                        if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" }
                    }
                }
                if (expired) return@Column
                if (thread == null) {
                    val results = remember(groups, query) {
                        val term = query.trim()
                        groups.values.mapNotNull { rows -> rows.firstOrNull {
                            it.title.contains(term, true) || it.sender.contains(term, true) || it.text.contains(term, true)
                        } }
                    }
                    LazyColumn(state = list) {
                        if (results.isEmpty()) item { Text(stringResource(R.string.no_matches), Modifier.padding(16.dp)) }
                        items(results, key = { it.id }) { row ->
                            HorizontalDivider(color = palette.outlineVariant)
                            Column(Modifier.fillMaxWidth().clickable { focus.clearFocus(); selected = row.key }.padding(16.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(row.title, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Text("${row.sender}: ${row.text}", style = type.bodyMedium, maxLines = 2,
                                    color = palette.onSurfaceVariant, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                } else key(selected) {
                    val match = thread.indexOfFirst { it.sender.contains(query.trim(), true) || it.text.contains(query.trim(), true) }
                    val index = if (query.isBlank() || match < 0) thread.lastIndex else thread.lastIndex - match
                    LazyColumn(state = rememberLazyListState(index)) {
                        items(thread.asReversed(), key = { it.id }) { row ->
                            HorizontalDivider(color = palette.outlineVariant)
                            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(row.sender, style = type.titleSmall)
                                Text(if (row.unread) stringResource(R.string.offline_unread, savedTime(row.timestamp)) else savedTime(row.timestamp),
                                    style = type.bodySmall, color = palette.onSurfaceVariant)
                                SelectionContainer { Text(row.text, style = type.bodyLarge) }
                            }
                        }
                    }
                }
            }
        }
    }
}
