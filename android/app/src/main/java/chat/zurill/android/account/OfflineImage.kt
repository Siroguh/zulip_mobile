package chat.zurill.android.account

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.android.workspace.*
import chat.zurill.core.*
import kotlinx.coroutines.*

/** Use the same upload placement and per-message limits as a conversation. Links
 * remain inert; the only image provider here is the open copy's saved files. */
@Composable
internal fun OfflineMarkdown(media: OfflineMedia, text: String) {
    val host = media.organization
    var source by remember(text) { mutableStateOf(false) }
    val blocks by produceState<List<Block>?>(null, text, host) {
        value = withContext(Dispatchers.Default) { media.markdown(text) }
    }
    SelectionContainer {
        val ready = blocks
        when {
            source -> Text(text, style = messageType.bodyMedium, fontFamily = mono)
            ready == null -> Spacer(Modifier.height(24.dp))
            ready.isEmpty() -> Text(text, style = messageType.bodyMedium)
            else -> BodyBlocks(ready, host) { image ->
                val file = remember(media, image.original) { media.image(image.original) }
                if (file != null) OfflineImage(media, file)
            }
        }
    }
    TextButton({ source = !source }) { Text(stringResource(if (source) R.string.hide_source else R.string.source)) }
}

@Composable
internal fun OfflineImage(media: OfflineMedia, file: OfflineAttachment, original: ByteArray? = null, open: (() -> Unit)? = null) {
    val blob = file.saved ?: return
    val svg = file.name.endsWith(".svg", ignoreCase = true)
    if ((!svg && !Attachment(file.name, "").isImage) || !media.available()) return
    val cache = LocalThumbnails.current
    val id = blob.id.toString()
    val thumbnail = original == null
    key(cache, blob, original) {
        var picture by remember { mutableStateOf(if (thumbnail) cache.upload(id) else null) }
        var drawing by remember { mutableStateOf<SvgPreview?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            if (picture != null) return@LaunchedEffect
            try {
                val bytes = original ?: media.read(file)
                if (svg) {
                    drawing = withContext(Dispatchers.Default) { svgPreview(bytes) }
                } else {
                    val image = decodeUpload(bytes, if (thumbnail) 720 else 2048)
                    ensureActive()
                    require(media.available())
                    if (thumbnail) cache.put(id, image)
                    picture = image
                }
            } catch (_: Exception) { ensureActive(); failed = true }
        }
        val frame = Modifier.fillMaxWidth().heightIn(max = if (thumbnail) 200.dp else 360.dp)
        val image = picture
        val vector = drawing
        if (failed) {
            if (!thumbnail) Text(stringResource(R.string.image_error), style = type.bodySmall)
        } else if (vector != null) {
            SvgPicture(file.name, vector, frame.aspectRatio(vector.ratio.coerceIn(1f, 3f)),
                failed = { failed = true }, open = open)
        } else if (image != null) {
            var expanded by remember { mutableStateOf(false) }
            val ratio = (image.bitmap.width.toFloat() / image.bitmap.height).coerceIn(1f, 3f)
            Box(frame.aspectRatio(ratio).clickable(onClickLabel = stringResource(R.string.open_image, file.name),
                onClick = open ?: { expanded = true })) {
                // Pass only decoded local data. No original URL or remote variant can be requested.
                UploadPicture(image, file.name, Modifier.fillMaxSize(), compact = thumbnail)
            }
            if (expanded) OfflineZoom(image, file.name) { expanded = false }
        }
    }
}

@Composable
private fun OfflineZoom(image: UploadImage, name: String, close: () -> Unit) {
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding()) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_close, stringResource(R.string.close), close)
                    Text(name, style = type.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                HorizontalDivider(color = palette.outlineVariant)
                ZoomableImage(image, name)
            }
        }
    }
}
