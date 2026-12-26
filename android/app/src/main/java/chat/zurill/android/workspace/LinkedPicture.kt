package chat.zurill.android.workspace

import android.graphics.ImageDecoder
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import android.widget.Toast
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.*

@Composable
internal fun LinkedPicture(media: LinkedMedia) {
    val cache = LocalThumbnails.current
    val downloads = LocalDownloads.current
    val key = "${media.kind}:${media.path}"
    val viewport = rememberSaveable(cache, key, saver = PreviewViewport.saver) { PreviewViewport() }
    val visible = viewport.visible
    var picture by remember(cache, key, visible) { mutableStateOf(if (visible) cache.upload(key) else null) }
    var failed by remember(cache, key) { mutableStateOf(false) }
    if (visible && !failed && picture == null) LaunchedEffect(cache, key) {
        try {
            val decoded = downloads.linkedMedia(media) { bytes ->
                when (media.kind) {
                    LinkedMedia.Kind.Image -> decodeUpload(bytes, 1080)
                    LinkedMedia.Kind.VideoThumbnail -> UploadImage(decodeImage(
                        ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 1080), null)
                    LinkedMedia.Kind.VideoFrame -> videoFrame(bytes)
                }
            }
            ensureActive()
            cache.put(key, decoded)
            picture = decoded
        } catch (_: Exception) {
            ensureActive()
            failed = true // The message retains the original link. Never retry against the external site.
        }
    }
    if (failed) return
    val ready = picture
    val video = media.kind != LinkedMedia.Kind.Image
    if (ready != null) SideEffect { viewport.measured(ready.bitmap) }
    val ratio = viewport.ratio ?: 1.6f
    val context = LocalContext.current
    val website = LocalWebsite.current
    val label = stringResource(if (video) R.string.linked_video_thumbnail else R.string.linked_image_preview, media.host)
    val open = stringResource(R.string.open_linked_media, media.host)
    Box(Modifier.widthIn(max = previewWidth(ratio)).fillMaxWidth().heightIn(min = 48.dp).aspectRatio(ratio).then(viewport.modifier).clip(control)
        .background(palette.surfaceContainer).border(1.dp, palette.outlineVariant, control)
        .clickable(enabled = ready != null, onClickLabel = open) {
            if (!website(media.href)) Toast.makeText(context, R.string.link_failed, Toast.LENGTH_SHORT).show()
        }, contentAlignment = Alignment.Center) {
        if (!visible) return@Box
        if (ready == null) CircularProgressIndicator(Modifier.size(24.dp))
        else {
            UploadPicture(ready, label, Modifier.fillMaxSize(), compact = true)
            if (video) Surface(shape = control, color = palette.surfaceContainerHigh) {
                Symbol(R.drawable.ms_play_arrow, Modifier.padding(8.dp), palette.onSurface)
            }
        }
    }
}

/** Give Android only bounded bytes from Camo or the upload transport, never a network URL. */
internal suspend fun videoFrame(bytes: ByteArray) = withContext(Dispatchers.IO) {
    val source = object : MediaDataSource() {
        override fun getSize() = bytes.size.toLong()
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (size == 0) return 0
            if (position < 0 || position >= bytes.size) return -1
            val start = position.toInt()
            val count = minOf(size, bytes.size - start)
            bytes.copyInto(buffer, offset, start, start + count)
            return count
        }
        override fun close() = Unit
    }
    MediaMetadataRetriever().use { reader ->
        reader.setDataSource(source)
        val width = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
        val height = reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        if (width !in 1..4096 || height !in 1..4096 || width * height > 3840 * 2160) throw PreviewLimitExceeded()
        ensureActive()
        val frame = requireNotNull(reader.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 1080, 1080))
        UploadImage(frame.asImageBitmap(), null)
    }
}
