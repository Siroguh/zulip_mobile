package chat.rill.android.account

import android.content.ContentResolver
import android.graphics.ImageDecoder
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.android.workspace.decodeImage
import chat.rill.android.workspace.LocalThumbnails
import chat.rill.android.workspace.MarkdownReview
import chat.rill.core.*
import java.nio.ByteBuffer
import java.util.UUID
import kotlinx.coroutines.*

@Composable
internal fun OfflineFileActions(copy: OfflineCopy, row: OfflineRow, saved: List<OfflineBlob>, files: OfflineFiles,
                               history: OfflineHistory?) {
    val context = LocalContext.current
    val transfer = history?.transfers?.state?.collectAsStateWithLifecycle()?.value
    val state = history?.state?.collectAsStateWithLifecycle()?.value
    val connected = history?.older?.collectAsStateWithLifecycle()?.value?.connected == true
    val ready = connected && state?.busy == false && state.problem == null && transfer?.busy != true
    val full = saved.size >= OfflineBlob.maxFiles || saved.sumOf { it.size } >= OfflineBlob.maxTotal
    var opened by remember { mutableStateOf<UUID?>(null) }
    if (connected && row.files.any { it.saved == null }) {
        Text(stringResource(if (full) R.string.offline_file_full else R.string.offline_file_limit),
            style = type.bodySmall, color = palette.onSurfaceVariant)
    }
    for (file in row.files) {
        val blob = file.saved
        if (blob == null && !connected) continue
        val active = transfer?.takeIf { it.message == row.id && it.fingerprint == file.fingerprint }
        HorizontalDivider(color = palette.outlineVariant)
        if (blob != null) OfflineImage(copy, file, files) { opened = blob.id }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(file.name, Modifier.weight(1f), style = type.titleSmall)
            if (blob == null) {
                TextButton({ history?.transfers?.change(copy, row, file) }, enabled = ready && !full) {
                    Text(stringResource(R.string.offline_file_keep))
                }
            } else {
                TextButton({ opened = blob.id }) {
                    Text(stringResource(R.string.offline_file_open, Formatter.formatShortFileSize(context, blob.size.toLong())))
                }
            }
        }
        if (active?.busy == true) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (active?.tooLarge == true) Text(stringResource(R.string.offline_file_large), color = palette.error)
        active?.problem?.let { ProblemText(it) }
        if (blob != null && opened == blob.id) key(blob.id) {
            OfflineFileDialog(copy, file.name, blob, files, ready, remove = {
                opened = null
                history?.transfers?.change(copy, row, file)
            }, close = { opened = null })
        }
    }
}

@Composable
internal fun OfflineImage(copy: OfflineCopy, file: OfflineAttachment, files: OfflineFiles, open: (() -> Unit)? = null) {
    val blob = file.saved ?: return
    if (!Attachment(file.name, "").isImage) return
    val cache = LocalThumbnails.current
    val id = blob.id.toString()
    var bitmap by remember(cache, id) { mutableStateOf(cache.get(id)) }
    LaunchedEffect(cache, files, blob) {
        if (bitmap != null) return@LaunchedEffect
        try {
            val bytes = files.read(blob)
            require(bytes.size == blob.size && copy.available(System.currentTimeMillis() / 1000))
            val image = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)), maxSide = 720)
            ensureActive()
            cache.put(id, image)
            bitmap = image
        } catch (_: Exception) { ensureActive() } // Open still provides details and recovery.
    }
    bitmap?.let { image ->
        val action = if (open == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.open_image, file.name), onClick = open)
        Image(image, file.name, Modifier.fillMaxWidth().heightIn(max = 200.dp).then(action))
    }
}

@Composable
private fun OfflineFileDialog(copy: OfflineCopy, name: String, blob: OfflineBlob, files: OfflineFiles,
                              canRemove: Boolean, remove: () -> Unit, close: () -> Unit) {
    var data by remember { mutableStateOf<ByteArray?>(null) }
    var failed by remember { mutableStateOf(false) }
    var image by remember { mutableStateOf<ImageBitmap?>(null) }
    var text by remember { mutableStateOf<String?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var result by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val bytes = data
        if (uri != null && bytes != null) scope.launch {
            exporting = true
            result = try {
                withContext(Dispatchers.IO) {
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT && copy.available(System.currentTimeMillis() / 1000))
                    requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                R.string.file_saved
            } catch (_: Exception) { ensureActive(); R.string.file_save_error }
            exporting = false
        }
    }
    LaunchedEffect(files, blob) {
        val bytes = try {
            files.read(blob).also { require(it.size == blob.size && copy.available(System.currentTimeMillis() / 1000)) }
        } catch (_: Exception) { ensureActive(); failed = true; return@LaunchedEffect }
        data = bytes
        try {
            if (Attachment(name, "").isImage) image = decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(bytes)))
            else if (bytes.size <= 64 * 1024 && name.substringAfterLast('.').lowercase() in setOf("txt", "md", "csv", "json", "log")) {
                text = bytes.decodeToString(throwOnInvalidSequence = true)
            }
        } catch (_: Exception) { ensureActive() } // The original can still be exported.
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(name, style = type.titleLarge, maxLines = 3) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (failed) Text(stringResource(R.string.offline_file_failed), color = palette.error)
            else if (data == null || exporting) LinearProgressIndicator(Modifier.fillMaxWidth())
            image?.let { Image(it, name, Modifier.fillMaxWidth().heightIn(max = 360.dp)) }
            text?.let {
                if (name.endsWith(".md", ignoreCase = true)) MarkdownReview(it, widgets = false, sourceToggle = true)
                else SelectionContainer { Text(it, style = type.bodyMedium) }
            }
            if (data != null) {
                Text(stringResource(R.string.offline_file_external), style = type.bodySmall)
                ActionButton(stringResource(R.string.offline_file_export), !exporting, secondary = true) { picker.launch(name) }
                if (result != 0) Text(stringResource(result), style = type.bodyMedium)
            }
            if (canRemove) TextButton(remove, enabled = !exporting) {
                Text(stringResource(R.string.offline_file_remove), color = palette.error)
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}
