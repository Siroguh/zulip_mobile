package chat.zurill.android.workspace

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.print.PrintManager
import android.widget.Toast
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.graphics.scale
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.*

@Composable
internal fun PrintDialog(state: Workspace, close: () -> Unit) {
    val activity = LocalActivity.current
    val clock = LocalClock.current
    val empty = LocalEmptyTopic.current
    val muted = stringResource(R.string.muted_user)
    val host = LocalConversationLinks.current.origin.removePrefix("https://")
    val downloads = LocalDownloads.current
    val cache = LocalThumbnails.current
    // Drop the previous selection immediately if visibility or the loaded window changes.
    val result = remember(state.screen, state.messages, state.mutedUsers, state.mutesLoaded, state.policies, state.subscriptions,
        state.topicMoves, state.loading, state.changing, state.problem, state.previews.images, host, downloads, empty, muted) {
        mutableStateOf<PrintSelection?>(null)
    }
    key(result) {
        var selection by result
        LaunchedEffect(Unit) { selection = state.printSelection(empty, muted, host, downloads.pendingThumbnailFormat.value) }
        val ready = selection as? PrintSelection.Ready
        val rows = ready?.messages
        var include by remember { mutableStateOf(false) }
        var attempt by remember { mutableIntStateOf(0) }
        var pictures by remember(include, attempt) { mutableStateOf<List<Bitmap?>?>(null) }
        if (include && ready != null) LaunchedEffect(attempt) {
            pictures = ready.thumbnails.map { image ->
                try { downloads.printBitmap(cache, image) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { null }
            }
        }
        val loaded = pictures
        AlertDialog(onDismissRequest = close, containerColor = palette.surface,
            title = { Text(stringResource(R.string.print_messages), style = type.titleLarge) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(state.screen.rangeLabel(), style = type.titleMedium)
                when {
                    rows != null -> {
                        Text(pluralStringResource(R.plurals.print_count, rows.size, rows.size), style = type.labelLarge)
                        if (state.more || state.newer || state.historyLimited) Text(stringResource(R.string.print_scope))
                        Text(stringResource(R.string.print_text))
                        if (ready.thumbnails.isNotEmpty()) {
                            MemberChoice(stringResource(R.string.print_images), ready.thumbnails.size.toString(), include, true) {
                                include = !include
                            }
                            if (include) {
                                Text(stringResource(R.string.print_images_info), style = type.bodySmall)
                                if (ready.limited) Text(stringResource(R.string.print_images_limit), style = type.bodySmall)
                                if (loaded == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                                else if (loaded.any { it == null }) {
                                    Text(stringResource(R.string.print_images_missing, loaded.count { it != null }, loaded.size))
                                    TextButton({ attempt++ }) { Text(stringResource(R.string.retry)) }
                                }
                            }
                        }
                    }
                    selection == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    else -> Text(stringResource(if (selection == PrintSelection.Empty) R.string.print_empty else R.string.print_large))
                }
            } },
            confirmButton = { if (rows != null && activity != null) TextButton(enabled = !include || loaded != null, onClick = {
                val title = activity.getString(R.string.print_job)
                val job = try {
                    activity.getSystemService(PrintManager::class.java)?.print(title,
                        MessageDocument(activity.applicationContext, rows, clock, title, loaded.orEmpty()), null)
                } catch (_: RuntimeException) { null }
                if (job == null) Toast.makeText(activity, R.string.print_unavailable, Toast.LENGTH_LONG).show()
                else close()
            }) { Text(stringResource(R.string.print_preview)) } },
            dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
    }
}

/** PDF canvases require software bitmaps. Retain one still per reviewed slot, at most 8 × 512² pixels. */
private suspend fun Downloads.printBitmap(cache: ThumbnailCache, image: Thumbnail): Bitmap = withContext(Dispatchers.Default) {
    val cached = cache.upload(image.path)?.bitmap?.asAndroidBitmap()
    val bitmap = cached ?: thumbnail(image) { bytes ->
        decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), software = true, maxSide = 512).asAndroidBitmap()
    }
    val software = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap else requireNotNull(bitmap.copy(Bitmap.Config.ARGB_8888, false))
    val scale = 512f / maxOf(software.width, software.height)
    if (scale >= 1f) software else software.scale(maxOf(1, (software.width * scale).toInt()),
        maxOf(1, (software.height * scale).toInt()), true)
}
