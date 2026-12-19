package chat.rill.android.workspace

import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive

internal class ThumbnailCache : LruCache<String, ImageBitmap>(8 * 1024 * 1024) {
    override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
}

internal val LocalThumbnails = staticCompositionLocalOf<ThumbnailCache> { error("No workspace") }

@Composable
internal fun MessageImage(image: InlineImage, organization: String) {
    val thumbnail = remember(image, organization) { Thumbnail.from(image, organization) } ?: return
    val downloads = LocalDownloads.current
    val cache = LocalThumbnails.current
    var bitmap by remember(cache, thumbnail.path) { mutableStateOf(cache.get(thumbnail.path)) }
    var failed by remember(cache, thumbnail.path) { mutableStateOf(false) }
    LaunchedEffect(cache, thumbnail.path) {
        if (bitmap != null) return@LaunchedEffect
        try {
            val decoded = downloads.thumbnail(thumbnail) { bytes ->
                decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 720)
            }
            ensureActive()
            cache.put(thumbnail.path, decoded)
            bitmap = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true
        }
    }
    val file = thumbnail.file
    val open = stringResource(R.string.open_image, file.name)
    val ratio = (image.ratio ?: 1.6f).coerceIn(1f, 3f)
    Box(Modifier.widthIn(max = 320.dp).fillMaxWidth().aspectRatio(ratio).clip(control)
        .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
        .clickable(onClickLabel = open) { downloads.open(file) }, contentAlignment = Alignment.Center) {
        val ready = bitmap
        when {
            ready != null -> Image(ready, file.name, Modifier.fillMaxSize())
            failed -> Text(open, Modifier.padding(12.dp), style = type.labelLarge, color = palette.secondary)
            else -> CircularProgressIndicator(Modifier.size(24.dp))
        }
    }
}
