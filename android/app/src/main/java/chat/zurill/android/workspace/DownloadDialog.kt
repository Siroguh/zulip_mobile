package chat.zurill.android.workspace

import android.content.ContentResolver
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import java.io.FileNotFoundException

internal val LocalDownloads = staticCompositionLocalOf<Downloads> { error("No workspace") }

@Composable
internal fun ShareAttachment(downloads: Downloads, file: Attachment, original: MediaOriginal? = null) {
    key(downloads, file) {
        val export = Export(R.string.share_file, file.name) {
            if (original != null) original.write(it) else downloads.temporaryCopy(file, it)
        }
        ShareFiles(listOf(export), R.string.share_file)
    }
}

@Composable
internal fun DownloadDialog(store: WorkspaceStore, workspace: Workspace, demo: Boolean, lookup: LookupPage?, openMedia: (() -> Unit)?) {
    val downloads = store.downloads
    val organization = store.client.uploadHost
    val state by downloads.panel.collectAsStateWithLifecycle()
    val panel = state ?: return
    val context = LocalContext.current
    val resolver = context.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) downloads.save {
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
        }
    }
    val file = panel.attachment
    if ((file.isImage || file.isVideo || file.isAudio) && !panel.saving && !panel.saved && panel.problem == null) {
        val owned by store.uploads.state.collectAsStateWithLifecycle()
        val overview = lookup?.mediaChat != null
        val gallery = remember(owned, lookup, workspace.screen, workspace.messages, workspace.mutedUsers, workspace.policies,
            workspace.subscriptions, organization) {
            val list = owned
            when {
                overview -> requireNotNull(lookup).media.map { it.file }
                list == null -> workspace.gallery(organization, lookup)
                else -> list.view.rows(list.snapshot?.files.orEmpty()).map { it.attachment }.filter { it.isImage || it.isVideo }
            }
        }
        val browse = openMedia.takeIf { owned == null && lookup == null && file in gallery }
        MediaViewer(downloads, panel, gallery, if (demo) "" else "https://$organization", browse,
            if (overview) store.lookup::selectMedia else downloads::switchMedia) {
            picker.launch(panel.attachment.name)
        }
        return
    }
    AlertDialog(onDismissRequest = downloads::close, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(if (panel.saved) R.string.file_saved else R.string.save_file), Modifier.weight(1f), style = type.titleLarge)
            if (!panel.saving && !panel.saved) ShareAttachment(downloads, file)
        } },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(panel.attachment.name, style = type.bodyLarge)
            if (panel.saving) {
                val total = panel.total
                val bytes = Formatter.formatShortFileSize(context, panel.bytes)
                if (total == null || total <= 0L) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(bytes, style = type.bodyMedium)
                } else {
                    LinearProgressIndicator({ panel.bytes.toFloat() / total }, Modifier.fillMaxWidth())
                    Text("$bytes / ${Formatter.formatShortFileSize(context, total)}", style = type.bodyMedium)
                }
            }
            panel.problem?.let {
                if (it == Problem.Storage) Text(stringResource(R.string.file_save_error), color = palette.error)
                else ProblemText(it)
            }
        } }, confirmButton = {
            if (panel.saved) TextButton(downloads::close) { Text(stringResource(R.string.done)) }
            else if (!panel.saving) TextButton({ picker.launch(panel.attachment.name) }) { Text(stringResource(R.string.choose_location)) }
        }, dismissButton = {
            if (!panel.saved) TextButton(downloads::close) { Text(stringResource(R.string.cancel)) }
        })
}
