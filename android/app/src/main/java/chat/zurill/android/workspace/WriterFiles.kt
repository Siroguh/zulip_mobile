package chat.zurill.android.workspace

import android.content.ContentResolver
import android.content.Intent
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Process
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.*
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.nio.ByteBuffer
import kotlinx.coroutines.*

/** Freeze the whole batch before showing it. A provider can omit or understate its size. */
internal suspend fun readWriterFiles(existing: List<WritingFile>, count: Int, images: Boolean,
                                     document: (Int) -> Upload): List<WritingFile> = withContext(Dispatchers.IO) {
    if (count !in 1..(WRITING_FILE_LIMIT - existing.size)) throw PreviewLimitExceeded()
    var remaining = WRITING_BYTE_LIMIT - existing.sumOf { it.size }
    existing + List(count) { index ->
        ensureActive()
        val source = document(index)
        val mime = source.mime?.substringBefore(';')?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        require(!images || mime.startsWith("image/"))
        if ((source.size ?: 0L) > remaining) throw PreviewLimitExceeded()
        val bytes = source.open().use { it.readNBytes(remaining + 1) }
        if (bytes.size > remaining) throw PreviewLimitExceeded()
        remaining -= bytes.size
        WritingFile(source.name, mime, bytes)
    }
}

/** Only remembered while this panel, account, conversation and request are current. */
internal class WriterFiles {
    var inputs by mutableStateOf(emptyList<WritingFile>())
    var selected by mutableStateOf(emptySet<WritingFile>())
    var busy by mutableStateOf(false)
        private set
    var notice by mutableStateOf<Int?>(null)
    private var pending: Any? = null

    // A result must match the exact picker or output that started this operation, even for identical names.
    fun launch(target: Any, action: () -> Unit) {
        if (busy) return
        pending = target
        busy = true
        notice = null
        try { action() } catch (_: Exception) {
            finish()
            notice = R.string.writer_picker_error
        }
    }

    fun take(target: Any): Boolean {
        if (pending !== target) return false
        pending = null
        return true
    }

    fun finish() {
        pending = null
        busy = false
    }
}

@Composable
internal fun WriterPickers(files: WriterFiles, enabled: Boolean, current: () -> Boolean) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    fun picked(uris: List<Uri>, source: AttachmentSource) {
        if (!files.take(source)) return
        if (uris.isEmpty() || !current()) {
            files.finish()
            return
        }
        scope.launch {
            try {
                val selection = readWriterFiles(files.inputs, uris.size, source == AttachmentSource.Media) { index ->
                    if (index == 0) app.requireFileGrants(uris)
                    app.contentResolver.document(uris[index])
                }
                if (current()) files.inputs = selection
            } catch (e: Exception) {
                ensureActive()
                files.notice = if (e is PreviewLimitExceeded) R.string.writer_limit_error else R.string.writer_read_error
            } finally { files.finish() }
        }
    }
    val documents = rememberLauncherForActivityResult(remember { OpenMultipleDocuments() }) { picked(it, AttachmentSource.Files) }
    val photos = rememberLauncherForActivityResult(remember { PickMultipleVisualMedia(WRITING_FILE_LIMIT) }) {
        picked(it, AttachmentSource.Media)
    }
    val available = enabled && files.inputs.size < WRITING_FILE_LIMIT
    WriterAction(R.drawable.ms_image, R.string.writer_pick_images, available) {
        if (current()) files.launch(AttachmentSource.Media) {
            photos.launch(PickVisualMediaRequest.Builder().setMediaType(PickVisualMedia.ImageOnly).setOrderedSelection(true).build())
        }
    }
    WriterAction(R.drawable.ms_attach_file, R.string.writer_pick_files, available) {
        if (current()) files.launch(AttachmentSource.Files) { documents.launch(arrayOf("*/*")) }
    }
}

@Composable
internal fun WriterInputs(inputs: List<WritingFile>, remove: ((WritingFile) -> Unit)? = null, enabled: Boolean = true) {
    if (inputs.isEmpty()) return
    Text(stringResource(R.string.writer_inputs), Modifier.semantics { heading() }, style = type.titleSmall)
    for (file in inputs) key(file) {
        WriterFileRow(file) {
            if (remove != null) WriterAction(R.drawable.ms_close, stringResource(R.string.share_exclude, file.name), enabled) {
                remove(file)
            }
        }
    }
}

@Composable
internal fun WriterOutputs(outputs: List<WritingFile>, files: WriterFiles, enabled: Boolean, canAttach: Boolean,
                          current: () -> Boolean) {
    if (outputs.isEmpty()) return
    Text(stringResource(R.string.writer_outputs), Modifier.semantics { heading() }, style = type.titleSmall)
    Text(stringResource(if (canAttach) R.string.writer_review_files else R.string.writer_upload_unavailable),
        style = type.bodySmall, color = palette.onSurfaceVariant)
    for (file in outputs) key(file) {
        WriterFileRow(file) {
            SaveWriterFile(file, files, enabled, current)
            val label = stringResource(R.string.writer_select, file.name)
            Checkbox(file in files.selected, { selected ->
                files.selected = if (selected) files.selected + file else files.selected - file
            }, Modifier.size(48.dp).semantics { contentDescription = label }, enabled = enabled && canAttach)
        }
    }
}

@Composable
private fun WriterFileRow(file: WritingFile, actions: @Composable RowScope.() -> Unit) {
    HorizontalDivider(color = palette.outlineVariant)
    var large by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val preview by produceState<ImageBitmap?>(null) {
        if (!file.mime.startsWith("image/") && !Attachment(file.name, "").isImage) return@produceState
        try {
            value = withContext(Dispatchers.IO) {
                decodeImage(ImageDecoder.createSource(ByteBuffer.wrap(file.bytes())), maxSide = 512)
            }
        } catch (_: Exception) { ensureActive(); failed = true }
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        preview?.let { image ->
            val action = stringResource(if (large) R.string.writer_shrink else R.string.writer_enlarge)
            Image(image, file.name, Modifier.padding(end = 8.dp).size(48.dp).clickable(onClickLabel = action) { large = !large })
        }
        Column(Modifier.weight(1f)) {
            Text(file.name, style = type.titleSmall)
            Text("${file.mime} · ${uploadSize(file.size.toLong())}", style = type.bodySmall, color = palette.onSurfaceVariant)
            if (failed) Text(stringResource(R.string.writer_no_preview), style = type.bodySmall, color = palette.onSurfaceVariant)
        }
        actions()
    }
    if (large) preview?.let { image ->
        Image(image, file.name, Modifier.fillMaxWidth().heightIn(max = 320.dp)
            .clickable(onClickLabel = stringResource(R.string.writer_shrink)) { large = false })
    }
}

@Composable
private fun SaveWriterFile(file: WritingFile, files: WriterFiles, enabled: Boolean, current: () -> Boolean) {
    val app = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(remember(file) { CreateDocument(file.mime) }) { uri ->
        if (!files.take(file)) return@rememberLauncherForActivityResult
        if (uri == null || !current()) {
            files.finish()
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT && !uri.authority.isNullOrBlank())
                    app.enforceUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_WRITE_URI_PERMISSION, null)
                    ensureActive()
                    check(current())
                    checkNotNull(app.contentResolver.openOutputStream(uri, "wt")).use {
                        val bytes = file.bytes()
                        ensureActive()
                        check(current())
                        it.write(bytes)
                    }
                }
                files.notice = R.string.file_saved
            } catch (_: Exception) {
                ensureActive()
                files.notice = R.string.file_save_error
            } finally { files.finish() }
        }
    }
    WriterAction(R.drawable.ms_download, stringResource(R.string.writer_save, file.name), enabled) {
        if (current()) files.launch(file) { picker.launch(file.name) }
    }
}
