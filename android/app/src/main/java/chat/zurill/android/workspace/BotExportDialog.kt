package chat.zurill.android.workspace

import android.content.ContentResolver
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.io.FileNotFoundException
import kotlinx.coroutines.*

@Composable
internal fun BotExportDialog(users: OrganizationUsers, panel: UsersPanel, review: BotExport, me: Long) {
    val exports = users.exports
    val clipboard = LocalClipboard.current
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        if (uri != null) exports.export(review, ExportDestination.File) { content ->
            withContext(Dispatchers.IO) {
                require(uri.scheme == ContentResolver.SCHEME_CONTENT)
                val stream = resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
                stream.use {
                    ensureActive()
                    it.write(content.toByteArray())
                }
            }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        if (exports.state.value?.saving == true) exports.close()
    }
    val busy = panel.loading || review.saving
    val error = panel.problem
    val allowed = review.current(panel, me)
    AlertDialog(onDismissRequest = exports::close, containerColor = palette.surface,
        title = { Text(stringResource(if (review.batch) R.string.export_botserverrc else R.string.export_zuliprc), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            when {
                review.completed != null -> Text(stringResource(if (review.completed == ExportDestination.File) R.string.file_saved else R.string.config_copied))
                error != null -> {
                    ProblemText(error)
                    TextButton(users::open) { Text(stringResource(R.string.retry)) }
                }
                !allowed -> Text(stringResource(R.string.export_changed), color = palette.error)
                else -> {
                    Text(stringResource(when {
                        review.batch -> R.string.botserverrc_note
                        review.includesToken -> R.string.zuliprc_outgoing_note
                        else -> R.string.zuliprc_note
                    }))
                    for (bot in review.bots) Column {
                        Text(stringResource(R.string.user_identity, bot.person.name, bot.person.id), style = type.titleSmall)
                        Text(bot.botEmail.orEmpty(), style = type.bodyMedium, color = palette.onSurfaceVariant)
                    }
                    Text(stringResource(R.string.config_private), style = type.bodyMedium)
                    review.problem?.let {
                        if (it == Problem.Storage) Text(stringResource(R.string.config_write_error), color = palette.error)
                        else ProblemText(it)
                    }
                    if (!review.batch) ActionButton(stringResource(R.string.copy_config), enabled = !busy, secondary = true) {
                        exports.export(review, ExportDestination.Clipboard) { clipboard.copySensitive(it) }
                    }
                }
            }
        } }, confirmButton = {
            if (review.completed == null && allowed && error == null) TextButton({ picker.launch(review.filename) }, enabled = !busy) {
                Text(stringResource(R.string.save_file))
            }
        }, dismissButton = { TextButton(exports::close) {
            Text(stringResource(if (review.completed != null) R.string.done else R.string.cancel))
        } })
}
