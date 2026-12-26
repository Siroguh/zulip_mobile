package chat.zurill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.ensureActive

@Composable
internal fun GifPickerDialog(panel: GifPanel, picker: GifPicker, showImages: Boolean, select: (GifItem) -> Unit) {
    val demo = LOCAL_WORKSPACES && panel.provider !is GifProvider
    if (demo) LaunchedEffect(picker) { if (!panel.submitted) picker.search() }
    Dialog(onDismissRequest = picker::close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        val keyboard = LocalSoftwareKeyboardController.current
        fun submit() {
            keyboard?.hide()
            picker.search()
        }
        Surface(Modifier.imePadding().padding(12.dp).widthIn(max = 600.dp).fillMaxWidth().heightIn(max = 700.dp),
            shape = MaterialTheme.shapes.large, color = palette.surface) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.insert_gif), style = type.titleLarge)
                        Text(if (demo) stringResource(R.string.gif_demo) else stringResource(R.string.gif_provider, panel.provider.label),
                            style = type.labelLarge, color = palette.onSurfaceVariant)
                    }
                    Tool(R.drawable.ms_close, stringResource(R.string.close), onClick = picker::close)
                }
                if (!demo) Text(stringResource(R.string.gif_privacy, panel.provider.label), style = type.bodyMedium)
                if (!showImages) Text(stringResource(R.string.gif_link_only), style = type.bodyMedium, color = palette.onSurfaceVariant)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Field(panel.query, picker::query, stringResource(R.string.gif_search), Modifier.weight(1f),
                        keyboard = KeyboardOptions(imeAction = ImeAction.Search), actions = KeyboardActions(onSearch = { submit() }),
                        trailing = { if (panel.query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { picker.query("") } })
                    if (panel.query.isBlank()) TextButton(::submit, enabled = !panel.loading) { Text(stringResource(R.string.gif_featured)) }
                    else Tool(R.drawable.ms_search, stringResource(R.string.gif_submit)) { submit() }
                }
                if (panel.submitted) key(panel.query) {
                    if (panel.items.isEmpty() && !panel.loading && panel.problem == null) Text(stringResource(R.string.no_matches))
                    LazyVerticalGrid(GridCells.Adaptive(144.dp), Modifier.weight(1f, fill = false),
                        verticalArrangement = Arrangement.spacedBy(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        itemsIndexed(panel.items, key = { _, item -> item.link }) { index, item ->
                            GifTile(item, index, picker) { select(item) }
                        }
                        item(span = { GridItemSpan(maxLineSpan) }) {
                            when {
                                panel.loading -> LinearProgressIndicator(Modifier.fillMaxWidth())
                                panel.problem != null -> Column {
                                    ProblemText(requireNotNull(panel.problem))
                                    TextButton({ picker.search(more = panel.next != null) }) { Text(stringResource(R.string.retry)) }
                                }
                                panel.next != null -> TextButton({ picker.search(more = true) }) { Text(stringResource(R.string.gif_more)) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun GifTile(item: GifItem, index: Int, picker: GifPicker, select: () -> Unit) {
    val label = item.title.ifBlank { stringResource(R.string.gif_result, index + 1) }
    val cache = LocalThumbnails.current
    var picture by remember(cache, item) { mutableStateOf(cache.upload(item.preview)) }
    var failed by remember(cache, item) { mutableStateOf(false) }
    if (!failed && picture == null) LaunchedEffect(cache, item) {
        try {
            val decoded = picker.preview(item) { decodeUpload(it, 320) }
            ensureActive()
            cache.put(item.preview, decoded)
            picture = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    Box(Modifier.fillMaxWidth().aspectRatio(1.25f).clip(control).background(palette.surfaceContainer)
        .border(1.dp, palette.outlineVariant, control).clickable(enabled = picture != null,
            onClickLabel = stringResource(R.string.insert), onClick = {
                // Reuse the chosen preview for the outgoing message without contacting the provider again.
                picture?.let { cache.put(item.link, it) }
                select()
            }), contentAlignment = Alignment.Center) {
        val ready = picture
        when {
            ready != null -> UploadPicture(ready, label, Modifier.fillMaxSize(), compact = true)
            failed -> TextButton({ failed = false }) { Text(stringResource(R.string.retry)) }
            else -> CircularProgressIndicator(Modifier.size(24.dp))
        }
    }
}
