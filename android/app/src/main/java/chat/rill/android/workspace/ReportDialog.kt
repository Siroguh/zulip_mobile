package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
private fun reasonName(key: String, reasons: Map<String, String>): String {
    reasons[key]?.takeIf { it.isNotBlank() }?.let { return it }
    return stringResource(when (key) {
        "harassment" -> R.string.harassment
        "inappropriate" -> R.string.inappropriate
        "norms" -> R.string.norms
        "spam" -> R.string.spam
        "other" -> R.string.other_reason
        else -> R.string.select_reason
    })
}

@Composable
internal fun ReportDialog(report: MessageReport, reasons: Map<String, String>, reports: Reports) {
    var expanded by remember { mutableStateOf(false) }
    AlertDialog(onDismissRequest = reports::close, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (report.submitted) R.string.report_sent else R.string.report_message), style = type.titleLarge) },
        text = {
            if (!report.submitted) Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (report.sending) LinearProgressIndicator(Modifier.fillMaxWidth())
                report.problem?.let { ProblemText(it) }
                Text(stringResource(R.string.report_notice), style = type.bodyMedium)
                Surface(shape = control, color = palette.surfaceContainerHigh) {
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        Text(report.message.sender.name, style = type.titleSmall)
                        Text(remember(report.message.html) { preview(report.message.html) }, style = type.bodyMedium,
                            maxLines = 4, overflow = TextOverflow.Ellipsis)
                    }
                }
                Box {
                    ActionButton(reasonName(report.reason, reasons), !report.sending, secondary = true) { expanded = true }
                    DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
                        for (reason in reasons.keys) DropdownMenuItem(text = { Text(reasonName(reason, reasons)) }, onClick = {
                            reports.edit(reason, report.description)
                            expanded = false
                        })
                    }
                }
                Field(report.description, { reports.edit(report.reason, it) }, stringResource(R.string.report_hint),
                    label = stringResource(if (report.reason == "other") R.string.report_required else R.string.report_optional),
                    enabled = !report.sending, maxLines = 6)
                Text("${report.length} / 1000", style = type.labelSmall, color = if (report.length > 1000) palette.error else palette.onSurfaceVariant)
            }
        }, confirmButton = {
            if (report.submitted) TextButton(reports::close) { Text(stringResource(R.string.done)) }
            else TextButton(reports::submit, enabled = report.valid && report.reason in reasons) { Text(stringResource(R.string.submit_report)) }
        }, dismissButton = {
            if (!report.submitted) TextButton(reports::close, enabled = !report.sending) { Text(stringResource(R.string.cancel)) }
        })
}
