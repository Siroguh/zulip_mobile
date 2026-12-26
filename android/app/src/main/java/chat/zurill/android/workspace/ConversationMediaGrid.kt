package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun ColumnScope.ConversationMediaGrid(page: LookupPage, lookup: ComposeLookup, organization: String, previews: Boolean) {
    val grid = rememberLazyGridState()
    var filter by remember(lookup) { mutableStateOf("") }
    fun change(text: String) {
        filter = text
        grid.requestScrollToItem(0)
    }
    Field(filter, ::change, stringResource(R.string.media_filter), Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        icon = R.drawable.ms_search) {
        if (filter.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { change("") }
    }
    val items = remember(page.media, filter) {
        val query = filter.trim()
        if (query.isEmpty()) page.media else page.media.filter {
            it.file.name.contains(query, ignoreCase = true) || it.sender.name.contains(query, ignoreCase = true)
        }
    }
    val format by LocalDownloads.current.pendingThumbnailFormat.collectAsStateWithLifecycle()
    val ready by rememberUpdatedState(page.more && !page.loading && page.problem == null)
    LaunchedEffect(grid) {
        // A page may contain only documents or hidden messages. Wait for another
        // scroll or the explicit button before fetching the next page in that case.
        snapshotFlow {
            val layout = grid.layoutInfo
            grid.isScrollInProgress && grid.lastScrolledForward && layout.visibleItemsInfo.isNotEmpty() &&
                layout.visibleItemsInfo.last().index >= layout.totalItemsCount - 5
        }.collect { nearEnd -> if (nearEnd && ready) lookup.older() }
    }
    LazyVerticalGrid(GridCells.Adaptive(144.dp), Modifier.fillMaxWidth().weight(1f).imePadding(), state = grid,
        contentPadding = PaddingValues(16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (items.isEmpty() && !page.loading && page.problem == null) item(span = { GridItemSpan(maxLineSpan) }) {
            Text(stringResource(if (filter.isBlank()) R.string.media_empty else R.string.no_matches), color = palette.onSurfaceVariant)
        }
        items(items, key = { it.file.url }) { item ->
            val thumbnail = remember(item, previews, organization, format) {
                if (previews && item.file.isImage) item.image?.let { Thumbnail.from(it, organization, format) } else null
            }
            MediaTile(item, thumbnail) { lookup.selectMedia(item.file) }
        }
        if (page.more && page.problem == null) item(span = { GridItemSpan(maxLineSpan) }) {
            TextButton(lookup::older, Modifier.fillMaxWidth(), enabled = !page.loading) { Text(stringResource(R.string.media_older)) }
        }
        if (page.limited) item(span = { GridItemSpan(maxLineSpan) }) { HistoryLimit() }
    }
}

@Composable
private fun MediaTile(item: GalleryItem, thumbnail: Thumbnail?, open: () -> Unit) {
    val file = item.file
    val kind = stringResource(if (file.isVideo) R.string.media_video else R.string.media_image)
    Column(Modifier.clip(control).border(1.dp, palette.outlineVariant, control)
        .clickable(onClickLabel = stringResource(R.string.open_image, file.name), role = Role.Button, onClick = open)) {
        val viewport = remember { PreviewViewport() }
        Box(Modifier.fillMaxWidth().aspectRatio(1.45f).then(viewport.modifier).background(palette.surfaceContainer), contentAlignment = Alignment.Center) {
            if (!viewport.visible) return@Box
            val preview = thumbnail?.let { rememberPicture(it.file, it, fallback = false, visible = true) }
            val bitmap = preview?.first?.bitmap
            when {
                bitmap != null -> Image(bitmap, kind, Modifier.fillMaxSize())
                preview?.second == false -> CircularProgressIndicator(Modifier.size(24.dp))
                else -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    if (file.isVideo) Symbol(R.drawable.ms_play_arrow, Modifier.size(32.dp))
                    Text(kind, style = type.labelLarge, color = palette.onSurfaceVariant)
                }
            }
        }
        Column(Modifier.padding(8.dp)) {
            Text(file.name, style = type.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(item.sender.displayName(), style = type.bodySmall, color = palette.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(timeLabel(item.timestamp, full = true), style = type.bodySmall, color = palette.onSurfaceVariant)
        }
    }
}
