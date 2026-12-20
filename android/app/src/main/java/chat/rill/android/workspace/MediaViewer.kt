package chat.rill.android.workspace

import android.content.ClipData
import android.graphics.ImageDecoder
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.*
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal suspend fun decodeImage(source: ImageDecoder.Source, software: Boolean = false, maxSide: Int = 2048) = withContext(Dispatchers.IO) {
    ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
        if (software) decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        val size = info.size
        val longest = maxOf(size.width, size.height)
        if (longest > 16384 || size.width.toLong() * size.height > 64_000_000) throw PreviewLimitExceeded()
        if (longest > maxSide) {
            val scale = maxSide.toFloat() / longest
            decoder.setTargetSize((size.width * scale).roundToInt().coerceAtLeast(1), (size.height * scale).roundToInt().coerceAtLeast(1))
        }
    }.asImageBitmap()
}

@Composable
internal fun MediaViewer(downloads: Downloads, file: Attachment, gallery: List<Attachment>, origin: String, save: () -> Unit) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val index = gallery.indexOfFirst { it.url == file.url }
    Dialog(downloads::close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), downloads::close)
                    Text(file.name, Modifier.weight(1f), style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(save) { Text(stringResource(R.string.save_file)) }
                }
                HorizontalDivider(color = palette.outlineVariant)
                key(file.url) {
                    if (file.isImage) Preview(downloads, file) else Playback(downloads, file)
                }
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ scope.launch {
                        clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(file.name, origin + file.url)))
                    } }) { Text(stringResource(R.string.copy_link)) }
                    Spacer(Modifier.weight(1f))
                    if (index >= 0 && gallery.size > 1) {
                        if (index > 0) Tool(R.drawable.ms_chevron_left,
                            stringResource(if (gallery[index - 1].isImage) R.string.previous_image else R.string.previous_video)) {
                            downloads.switchMedia(gallery[index - 1])
                        } else Spacer(Modifier.width(48.dp))
                        Text("${index + 1} / ${gallery.size}", style = type.labelMedium)
                        if (index < gallery.lastIndex) Tool(R.drawable.ms_chevron_right,
                            stringResource(if (gallery[index + 1].isImage) R.string.next_image else R.string.next_video)) {
                            downloads.switchMedia(gallery[index + 1])
                        } else Spacer(Modifier.width(48.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Preview(downloads: Downloads, file: Attachment) {
    var bitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        error = null
        try {
            bitmap = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(downloads.preview(file))))
        } catch (_: PreviewLimitExceeded) {
            error = R.string.large_image
        } catch (_: Exception) {
            ensureActive()
            error = R.string.image_error
        }
    }
    val image = bitmap
    if (image != null) return ZoomableImage(image, file.name)
    val problem = error
    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
        if (problem == null) CircularProgressIndicator()
        else Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(stringResource(problem), style = type.bodyLarge)
            if (problem != R.string.large_image) TextButton({ attempt++ }) { Text(stringResource(R.string.retry)) }
        }
    }
}

@Composable
internal fun ColumnScope.ZoomableImage(image: ImageBitmap, label: String) {
    var zoom by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    fun toggleZoom() {
        zoom = if (zoom == 1f) 2f else 1f
        offset = Offset.Zero
    }
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds(), contentAlignment = Alignment.Center) {
        Image(image, label, Modifier.fillMaxSize()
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
