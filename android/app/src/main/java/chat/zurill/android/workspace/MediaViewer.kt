package chat.zurill.android.workspace

import android.content.ClipData
import android.graphics.ImageDecoder
import android.os.ParcelFileDescriptor
import android.system.Os
import androidx.compose.foundation.Image
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.*
import java.io.OutputStream
import kotlin.math.roundToInt

internal suspend fun decodeImage(source: ImageDecoder.Source, software: Boolean = false, maxSide: Int = 2048,
                                 onAnimated: (() -> Unit)? = null) = withContext(Dispatchers.IO) {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        if (software) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val size = info.size
        val longest = maxOf(size.width, size.height)
        if (longest > 16384 || size.width.toLong() * size.height > 64_000_000) throw PreviewLimitExceeded()
        if (info.isAnimated) onAnimated?.invoke()
        if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest
            decoder.setTargetSize((size.width * scale).roundToInt().coerceAtLeast(1), (size.height * scale).roundToInt().coerceAtLeast(1))
        }
    }.asImageBitmap()
}

/** Keep the exact original for the current page, not the scaled preview or a storage URL. */
internal class MediaOriginal(private val downloads: Downloads, private val file: Attachment) {
    private var playback: ParcelFileDescriptor? = null

    @Synchronized fun replacePlayback(descriptor: ParcelFileDescriptor?) {
        playback?.close()
        playback = descriptor
    }

    suspend fun write(output: OutputStream) {
        val descriptor = synchronized(this) { playback?.dup() } ?: return downloads.temporaryCopy(file, output)
        descriptor.use {
            val buffer = ByteArray(64 * 1024)
            var offset = 0L
            val length = it.statSize
            while (offset < length) {
                currentCoroutineContext().ensureActive()
                val count = Os.pread(it.fileDescriptor, buffer, 0, buffer.size, offset)
                check(count > 0)
                output.write(buffer, 0, count)
                offset += count
            }
        }
    }
}

@Composable
internal fun MediaViewer(downloads: Downloads, panel: DownloadPanel, gallery: List<Attachment>, origin: String,
                         browse: (() -> Unit)?, select: (Attachment) -> Unit, save: () -> Unit) {
    val file = panel.attachment
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val original = remember(downloads, file) { MediaOriginal(downloads, file) }
    DisposableEffect(original) { onDispose { original.replacePlayback(null) } }
    val index = gallery.indexOfFirst { it.url == file.url }
    Dialog(downloads::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), downloads::close)
                    Text(file.name, Modifier.weight(1f), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(save) { Text(stringResource(R.string.save_file)) }
                    ShareAttachment(downloads, file, original)
                }
                HorizontalDivider(color = palette.outlineVariant)
                key(original) {
                    if (file.isImage) Preview(downloads, file, original) else Playback(downloads, file, original, panel.playVideo)
                }
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        TextButton({ scope.launch {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(file.name, origin + file.url)))
                        } }) { Text(stringResource(R.string.copy_link)) }
                    }
                    if (browse != null) Tool(R.drawable.ms_format_list_bulleted, stringResource(R.string.conversation_media)) {
                        downloads.close()
                        browse()
                    }
                    if (index >= 0 && gallery.size > 1) {
                        if (index > 0) Tool(R.drawable.ms_chevron_left,
                            stringResource(if (gallery[index - 1].isImage) R.string.previous_image else R.string.previous_video)) {
                            select(gallery[index - 1])
                        } else Spacer(Modifier.width(48.dp))
                        Text("${index + 1} / ${gallery.size}", style = type.labelMedium)
                        if (index < gallery.lastIndex) Tool(R.drawable.ms_chevron_right,
                            stringResource(if (gallery[index + 1].isImage) R.string.next_image else R.string.next_video)) {
                            select(gallery[index + 1])
                        } else Spacer(Modifier.width(48.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Preview(downloads: Downloads, file: Attachment, original: MediaOriginal) {
    val context = LocalContext.current.applicationContext
    var picture by remember { mutableStateOf<UploadImage?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        error = null
        try {
            picture = decodeUpload(context.cacheDir, { downloads.preview(file, it) }, original)
        } catch (_: PreviewLimitExceeded) {
            error = R.string.large_image
        } catch (_: Exception) {
            ensureActive()
            error = R.string.image_error
        }
    }
    val image = picture
    if (image != null) return ZoomableImage(image, file.name)
    val cache = LocalThumbnails.current
    val thumbnail = remember(cache, file) { cache.preview(file) }
    val problem = error
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (problem == null && thumbnail != null) {
            Image(thumbnail, file.name, Modifier.fillMaxSize())
            LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
        } else if (problem == null) CircularProgressIndicator()
        else Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(problem), style = type.bodyLarge)
            if (problem != R.string.large_image) TextButton({ attempt++ }) { Text(stringResource(R.string.retry)) }
        }
    }
}

@Composable
internal fun ColumnScope.ZoomableImage(picture: UploadImage, label: String) {
    val image = picture.bitmap
    var zoom by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    fun toggleZoom() {
        zoom = if (zoom == 1f) 2f else 1f
        offset = Offset.Zero
    }
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
        UploadPicture(picture, label, Modifier.fillMaxSize()
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { toggleZoom() }) }
            .pointerInput(image) {
                detectTransformGestures { center, pan, scale, _ ->
                    val next = (zoom * scale).coerceIn(1f, 6f)
                    val pivot = center - Offset(size.width / 2f, size.height / 2f)
                    val moved = pivot + (offset - pivot) * (next / zoom) + pan
                    val fit = minOf(size.width.toFloat() / image.width, size.height.toFloat() / image.height)
                    val dx = ((image.width * fit * next - size.width) / 2).coerceAtLeast(0f)
                    val dy = ((image.height * fit * next - size.height) / 2).coerceAtLeast(0f)
                    offset = Offset(moved.x.coerceIn(-dx, dx), moved.y.coerceIn(-dy, dy))
                    zoom = next
                }
            }.graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = offset.x; translationY = offset.y })
        Button(::toggleZoom, Modifier.align(Alignment.BottomCenter).padding(10.dp), shape = control,
            colors = ButtonDefaults.buttonColors(palette.surfaceContainerHigh, palette.onSurface)) {
            Text(stringResource(if (zoom == 1f) R.string.zoom_in else R.string.reset_zoom))
        }
    }
}
