package chat.zurill.android.account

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
import chat.zurill.android.workspace.Tabs
import chat.zurill.android.workspace.LocalReading
import chat.zurill.core.*
import kotlinx.coroutines.delay

@Composable
internal fun LaunchScreen(preview: LaunchPreview, account: AccountLabel, files: OfflineFiles?, dismiss: () -> Unit) {
    key(files, preview) {
        val media = remember { files?.let { OfflineMedia(preview.copy, it, account.id.origin.removePrefix("https://")) } }
        LocalReading { SavedLaunch(preview, account, media, dismiss) }
    }
}

@Composable
private fun SavedLaunch(preview: LaunchPreview, account: AccountLabel, media: OfflineMedia?, dismiss: () -> Unit) {
    val copy = preview.copy
    val at by preview.place.collectAsStateWithLifecycle()
    fun back() = at.back()?.let(preview::show) ?: dismiss()
    BackHandler { back() }
    LaunchedEffect(preview) {
        while (copy.available(System.currentTimeMillis() / 1000)) {
            delay(((copy.savedAt + OfflineCopy.lifetime) * 1000 - System.currentTimeMillis()).coerceIn(1, 60_000))
        }
        dismiss()
    }
    if (!copy.available(System.currentTimeMillis() / 1000)) return
    val selected = at.message?.let { id -> copy.rows.find { it.id == id } }
    val channel = at.channel?.let { id -> preview.channels.find { it.id == id } }
    val title = selected?.title ?: channel?.let { "#${it.name}" } ?: account.id.origin.removePrefix("https://")
    Column(Modifier.widthIn(max = 720.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (at.back() != null) Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), ::back)
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(title, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(account.email, style = type.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis, color = palette.onSurfaceVariant)
            }
            Tool(R.drawable.ms_close, stringResource(R.string.launch_dismiss), dismiss)
        }
        Text(stringResource(R.string.launch_sync, savedTime(copy.savedAt)), Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
            style = type.labelMedium, color = palette.onSurfaceVariant)
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (selected == null && channel == null) Tabs(at.tab) { preview.show(ReadingPlace(it.tab)) }
        if (selected != null) key(selected.key) {
            val rows = remember(preview) { copy.rows.filter { it.key == selected.key } }
            val list = rememberLazyListState(rows.indexOf(selected))
            LaunchedEffect(list) {
                snapshotFlow { list.firstVisibleItemIndex }.collect { index ->
                    if (list.isScrollInProgress) preview.show(at.copy(message = rows[index].id))
                }
            }
            LazyColumn(state = list) {
                items(rows, key = { it.id }) { row ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.sender, style = type.titleSmall)
                        Text(savedTime(row.timestamp), style = type.bodySmall, color = palette.onSurfaceVariant)
                        OfflineBody(row)
                        if (media != null) for (file in row.files) OfflineImage(media, file)
                    }
                }
            }
        } else key(at) {
            val channels = at.tab == Tab.Channels && channel == null
            val threads = remember(preview, at) { preview.threads(at) }
            LazyColumn {
                if (channels) items(preview.channels, key = { it.id }) { item ->
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable { preview.show(at.copy(channel = item.id)) }.heightIn(min = 52.dp)
                        .padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Symbol(if (item.private) R.drawable.ms_lock_fill else R.drawable.ms_tag)
                        Text(item.name, Modifier.padding(start = 10.dp), style = type.titleMedium)
                    }
                } else items(threads, key = { it.latest.key }) { thread ->
                    val row = thread.latest
                    HorizontalDivider(color = palette.outlineVariant)
                    Column(Modifier.fillMaxWidth().clickable { preview.show(at.copy(message = row.id)) }.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(row.title, style = type.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        OfflineSummary(row)
                    }
                }
                if (if (channels) preview.channels.isEmpty() else threads.isEmpty()) item {
                    Text(stringResource(R.string.launch_empty), Modifier.padding(16.dp), style = type.bodyMedium)
                }
            }
        }
    }
}
