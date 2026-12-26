package chat.zurill.android.account

import android.content.ContentResolver
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.util.UUID
import kotlinx.coroutines.*

@Composable
internal fun OfflineFileActions(media: OfflineMedia, row: OfflineRow, history: OfflineHistory?) {
    val copy = media.copy
    val saved = media.saved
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
        if (blob != null) OfflineImage(media, file) { opened = blob.id }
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
            OfflineFileDialog(media, file, ready, remove = {
                opened = null
                history?.transfers?.change(copy, row, file)
            }, close = { opened = null })
        }
    }
}

@Composable
private fun OfflineFileDialog(media: OfflineMedia, file: OfflineAttachment, canRemove: Boolean,
                              remove: () -> Unit, close: () -> Unit) {
    val name = file.name
    var data by remember { mutableStateOf<ByteArray?>(null) }
    var failed by remember { mutableStateOf(false) }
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
                    require(uri.scheme == ContentResolver.SCHEME_CONTENT && media.available())
                    requireNotNull(resolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                }
                R.string.file_saved
            } catch (_: Exception) { ensureActive(); R.string.file_save_error }
            exporting = false
        }
    }
    LaunchedEffect(file) {
        val bytes = try {
            media.read(file)
        } catch (_: Exception) { ensureActive(); failed = true; return@LaunchedEffect }
        data = bytes
        try {
            if (bytes.size <= 64 * 1024 && name.substringAfterLast('.').lowercase() in setOf("txt", "md", "csv", "json", "log")) {
                text = bytes.decodeToString(throwOnInvalidSequence = true)
            }
        } catch (_: Exception) { ensureActive() } // The original can still be exported.
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(name, style = type.titleLarge, maxLines = 3) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (failed) Text(stringResource(R.string.offline_file_failed), color = palette.error)
            else if (data == null || exporting) LinearProgressIndicator(Modifier.fillMaxWidth())
            data?.let { OfflineImage(media, file, it) }
            text?.let {
                if (name.endsWith(".md", ignoreCase = true)) OfflineMarkdown(media, it)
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
