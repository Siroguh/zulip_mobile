package chat.zurill.android.workspace

import android.content.ContentResolver
import android.provider.DocumentsContract
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.io.FileNotFoundException

private val ExportType?.label get() = when (this) {
    ExportType.Public -> R.string.public_export
    ExportType.Consenting -> R.string.consent_export
    ExportType.All -> R.string.all_export
    null -> R.string.unknown_export
}

@Composable
internal fun ExportsDialog(panel: ExportsPanel, exports: OrganizationExports, organization: String, demo: Boolean) {
    val resolver = LocalContext.current.applicationContext.contentResolver
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/gzip")) { uri ->
        if (uri == null) exports.save(null) else exports.save({
            require(uri.scheme == ContentResolver.SCHEME_CONTENT)
            resolver.openOutputStream(uri, "wt") ?: throw FileNotFoundException()
        }, discardPartial = { DocumentsContract.deleteDocument(resolver, uri) })
    }
    var creating by remember(panel) { mutableStateOf(false) }
    var removing by remember(panel) { mutableStateOf<OrganizationExport?>(null) }
    var saving by remember(panel) { mutableStateOf<OrganizationExport?>(null) }
    val list = rememberLazyListState()
    LaunchedEffect(panel.notice, panel.transfer?.target, panel.problem) {
        if (panel.notice != null || panel.transfer != null || panel.problem != null) list.scrollToItem(0)
    }
    if (creating) {
        StartExport(panel.choices, organization, { creating = false }) { creating = false; exports.create(panel, it) }
        return
    }
    (removing ?: saving)?.let { target ->
        val delete = removing != null
        val cancel = { removing = null; saving = null }
        AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
            title = { Text(stringResource(if (delete) R.string.delete_export else R.string.save_export)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(organization, style = type.titleMedium)
                ExportInfo(target, panel.names[target.creator])
                Text(stringResource(if (delete) R.string.delete_export_detail else R.string.save_export_detail))
            } }, confirmButton = {
                if (delete) TextButton({ cancel(); exports.delete(panel, target) }) { Text(stringResource(R.string.delete), color = palette.error) }
                else TextButton({
                    cancel()
                    if (exports.choose(target)) picker.launch("zulip-export-${target.id}.tar.gz")
                }) { Text(stringResource(R.string.choose_location)) }
            }, dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
        return
    }
    val close = { if (!panel.writing) exports.close() }
    Dialog(close, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = palette.surface) {
            Column(Modifier.safeDrawingPadding().wrapContentWidth().widthIn(max = 720.dp).fillMaxSize()) {
                Row(Modifier.fillMaxWidth().padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(R.drawable.ms_chevron_left, stringResource(R.string.back), close)
                    Text(stringResource(R.string.data_exports), Modifier.weight(1f), style = type.titleMedium)
                    if (!panel.busy) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), exports::refresh)
                }
                LazyColumn(state = list, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    item {
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(organization, style = type.titleMedium)
                            Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.demo_exports else R.string.data_exports_detail), style = type.bodySmall, color = palette.onSurfaceVariant)
                            if (panel.choices.isNotEmpty()) ActionButton(stringResource(R.string.new_export), !panel.busy) { creating = true }
                            if (panel.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            panel.transfer?.let { progress ->
                                val context = LocalContext.current
                                val bytes = Formatter.formatShortFileSize(context, progress.bytes)
                                val total = progress.total?.let { Formatter.formatShortFileSize(context, it) }
                                Text(if (total != null) "$bytes / $total" else bytes)
                                TextButton(exports::close) { Text(stringResource(R.string.cancel)) }
                            }
                            panel.notice?.let { notice -> Text(stringResource(when (notice) {
                                ExportNotice.Requested -> R.string.export_requested
                                ExportNotice.Unconfirmed -> R.string.export_unconfirmed
                                ExportNotice.Changed -> R.string.organization_changed
                                ExportNotice.Saved -> R.string.file_saved
                                ExportNotice.Deleted -> R.string.export_removed
                            })) }
                            panel.problem?.let {
                                if (it == Problem.Storage) Text(stringResource(R.string.file_save_error), color = palette.error)
                                else ProblemText(it)
                            }
                            if (!panel.busy && panel.problem == null && panel.rows.isEmpty()) Text(stringResource(R.string.no_exports))
                        }
                    }
                    items(panel.rows, key = { it.id }) { row ->
                        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            HorizontalDivider(Modifier.padding(bottom = 6.dp), color = palette.outlineVariant)
                            ExportInfo(row, panel.names[row.creator])
                            val status = stringResource(when (row.status) {
                                ExportStatus.Ready -> R.string.export_ready
                                ExportStatus.Pending -> R.string.export_pending
                                ExportStatus.Failed -> R.string.export_failed
                                ExportStatus.Deleted -> R.string.export_deleted
                                ExportStatus.PriorServer -> R.string.export_prior
                                ExportStatus.Unavailable -> R.string.export_unavailable
                            })
                            Text(row.ended?.let { "$status · ${timeLabel(it, true)}" } ?: status, style = type.bodyMedium)
                            if (row.status == ExportStatus.Ready) Row {
                                TextButton({ saving = row }, enabled = !panel.busy) { Text(stringResource(R.string.save_file)) }
                                TextButton({ removing = row }, enabled = !panel.busy) { Text(stringResource(R.string.delete), color = palette.error) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ExportInfo(row: OrganizationExport, name: String?) {
    Text(stringResource(R.string.export_title, row.id, stringResource(row.type.label)), style = type.titleSmall)
    Text("${name ?: "#${row.creator}"} · ${timeLabel(row.started, true)}", style = type.bodySmall, color = palette.onSurfaceVariant)
}

@Composable
private fun StartExport(options: List<ExportType>, organization: String, cancel: () -> Unit, create: (ExportType) -> Unit) {
    var selected by remember { mutableStateOf(ExportType.Public) }
    AlertDialog(onDismissRequest = cancel, containerColor = palette.surface,
        title = { Text(stringResource(R.string.new_export)) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(organization, style = type.titleMedium)
            SelectSetting(R.string.export_type, selected, options, options.size > 1, { stringResource(it.label) }) { selected = it }
            Text(stringResource(R.string.export_public_scope))
            when (selected) {
                ExportType.Public -> Text(stringResource(R.string.export_public_only))
                ExportType.Consenting -> Text(stringResource(R.string.export_consent_scope))
                ExportType.All -> Text(stringResource(R.string.export_all_scope), color = palette.error)
            }
            Text(stringResource(R.string.export_access))
        } }, confirmButton = { TextButton({ create(selected) }) { Text(stringResource(R.string.start_export)) } },
        dismissButton = { TextButton(cancel) { Text(stringResource(R.string.cancel)) } })
}
