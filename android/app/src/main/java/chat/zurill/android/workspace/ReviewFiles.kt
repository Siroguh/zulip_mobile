package chat.zurill.android.workspace

import android.text.format.Formatter
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.text.NumberFormat
import kotlinx.coroutines.ensureActive

@Composable
internal fun ReviewFiles(review: ComposerPanel.Files, tools: ComposerTools, editing: Boolean, limit: Int?, canAttach: Boolean) {
    val files = review.files
    val pending = files.firstOrNull { it.result == null }
    val uncertain = files.firstOrNull { it.uncertain }
    val busy = review.uploading != null
    var retry by remember(review) { mutableStateOf(false) }
    if (retry && uncertain != null) {
        RetryUpload(uncertain, { retry = false }) { retry = false; tools.upload(review, confirmed = true) }
        return
    }
    val close = if (busy) tools::stop else tools::close
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.upload_review), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            review.uploading?.let { file ->
                UploadProgress(pending)
                Text(stringResource(R.string.share_uploading, files.indexOfFirst { it.file === file } + 1, files.size, file.name),
                    style = type.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            val problem = review.problem
            if (problem != null) UploadProblem(problem, pending)
            else if (!canAttach) ProblemText(Problem.Forbidden)
            LazyColumn(Modifier.weight(1f, fill = false), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text(stringResource(if (review.replacesPaste) R.string.convert_paste_review else R.string.upload_review_note), style = type.bodyMedium)
                    if (limit != null) Text(stringResource(R.string.upload_limit, limit), style = type.bodySmall)
                }
                items(files) { row ->
                    SharedFileRow(row, limit, !busy && files.size > 1, problem != null && row == pending) { tools.exclude(row) }
                }
            }
        } }, confirmButton = {
            if (!busy) TextButton({ if (uncertain == null) tools.upload(review) else retry = true },
                enabled = canAttach && files.none { it.oversized(limit) }) {
                Text(stringResource(when {
                    pending?.confirmed != null -> R.string.resume_upload
                    uncertain != null -> R.string.share_retry
                    pending == null -> R.string.insert
                    editing -> R.string.upload_to_edit
                    else -> R.string.share_upload
                }))
            }
        }, dismissButton = { TextButton(close) { Text(stringResource(if (busy) R.string.share_stop else R.string.cancel)) } })
}

@Composable
internal fun RetryUpload(row: SharedFile, cancel: () -> Unit, confirm: () -> Unit) {
    val resume = row.confirmed != null
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(stringResource(if (resume) R.string.resume_upload_title else R.string.share_retry_title), style = type.titleLarge) },
        text = { Text(stringResource(if (resume) R.string.resume_upload_note else R.string.share_retry_warning, row.file.name)) },
        confirmButton = { TextButton(confirm) { Text(stringResource(if (resume) R.string.resume_upload else R.string.share_retry)) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}

@Composable
internal fun UploadProblem(problem: Problem, pending: SharedFile?) {
    if (pending?.confirmed != null && (problem == Problem.Server || problem == Problem.Network)) {
        Text(stringResource(R.string.upload_interrupted), color = palette.error, style = type.bodyMedium)
    } else ProblemText(problem)
}

@Composable
internal fun UploadProgress(row: SharedFile?) {
    val total = row?.file?.size
    val bytes = row?.confirmed
    if (total == null || total <= 0 || bytes == null) LinearProgressIndicator(Modifier.fillMaxWidth())
    else LinearProgressIndicator(progress = { bytes.toFloat() / total }, Modifier.fillMaxWidth())
}

@Composable
internal fun uploadSize(bytes: Long): String {
    if (bytes < 1024L * 1024) return Formatter.formatShortFileSize(LocalContext.current, bytes)
    val locale = LocalConfiguration.current.locales[0]
    val mib = remember(locale) { NumberFormat.getNumberInstance(locale).apply { maximumFractionDigits = 2 } }
    return stringResource(R.string.upload_mib, mib.format(bytes / 1048576.0))
}

@Composable
internal fun SharedFileRow(row: SharedFile, limit: Int?, removable: Boolean, failed: Boolean, remove: () -> Unit) {
    val size = row.file.size?.let { uploadSize(it) } ?: stringResource(R.string.share_unknown_size)
    val status = when {
        row.result != null -> R.string.share_uploaded
        row.oversized(limit) -> R.string.share_too_large
        row.confirmed != null -> null
        row.uncertain -> R.string.share_uncertain
        failed -> R.string.share_incomplete
        else -> null
    }
    HorizontalDivider(color = palette.outlineVariant)
    Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (!row.oversized(limit)) (row.file as? VisualUpload)?.let { file ->
            key(file) {
                val preview by produceState<ImageBitmap?>(null) {
                    try { value = file.thumbnail() } catch (_: Exception) { ensureActive() }
                }
                preview?.let { image ->
                    Image(image, null, Modifier.padding(end = 12.dp).size(56.dp).clip(control), contentScale = ContentScale.Crop)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            Text(row.file.name, style = type.titleSmall)
            val detail = when {
                status != null -> "$size · ${stringResource(status)}"
                row.confirmed != null -> stringResource(R.string.upload_progress, uploadSize(requireNotNull(row.confirmed)), size)
                else -> size
            }
            Text(detail, style = type.bodySmall,
                color = if (status != null && row.result == null) palette.error else palette.onSurfaceVariant)
        }
        if (removable) Tool(R.drawable.ms_close, stringResource(R.string.share_exclude, row.file.name), remove)
    }
}
