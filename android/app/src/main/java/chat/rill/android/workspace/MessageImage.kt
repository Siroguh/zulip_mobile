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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive

internal open class CachedImage(val bitmap: ImageBitmap) {
    open val bytes get() = bitmap.width * bitmap.height * 4
}

internal class ThumbnailCache {
    private val cache = object : LruCache<String, CachedImage>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: CachedImage) = value.bytes + key.length * 2
    }
    fun get(key: String) = cache.get(key)?.bitmap
    fun diagram(key: String) = cache.get(key) as? Drawing
    fun put(key: String, bitmap: ImageBitmap) = put(key, CachedImage(bitmap))
    fun put(key: String, image: CachedImage) { cache.put(key, image) }
}

internal val LocalThumbnails = staticCompositionLocalOf<ThumbnailCache> { error("No workspace") }

@Composable
internal fun MessageImage(image: InlineImage, organization: String) {
    val downloads = LocalDownloads.current
    // History can arrive before registration publishes the organization's formats.
    val format = if (image.pending) downloads.pendingThumbnailFormat.collectAsStateWithLifecycle().value else null
    val thumbnail = remember(image, organization, format) { Thumbnail.from(image, organization, format) } ?: return
    val cache = LocalThumbnails.current
    var bitmap by remember(cache, thumbnail.path) { mutableStateOf(cache.get(thumbnail.path)) }
    var failed by remember(cache, thumbnail.path, thumbnail.pending) { mutableStateOf(false) }
    val visible = !thumbnail.pending || LocalLifecycleOwner.current.lifecycle.currentStateAsState().value.isAtLeast(Lifecycle.State.STARTED)
    LaunchedEffect(cache, thumbnail.path, thumbnail.pending, visible) {
        if (!visible || failed || bitmap != null) return@LaunchedEffect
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
    Row(Modifier.widthIn(max = 368.dp).fillMaxWidth()) {
        Box(Modifier.weight(1f).aspectRatio(ratio).clip(control)
            .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
            .clickable(onClickLabel = open) { downloads.open(file) }, contentAlignment = Alignment.Center) {
            val ready = bitmap
            when {
                ready != null -> Image(ready, file.name, Modifier.fillMaxSize())
                failed -> Text(open, Modifier.padding(12.dp), style = type.labelLarge, color = palette.secondary)
                else -> CircularProgressIndicator(Modifier.size(24.dp))
            }
        }
        ShareAttachment(downloads, file)
    }
}
