package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.account.LOCAL_WORKSPACES
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.time.Instant
import java.time.ZoneId

@Composable
internal fun PushDevicesDialog(panel: PushPanel, account: String, demo: Boolean, refresh: () -> Unit,
                               close: () -> Unit, test: (PushPanel, Long) -> Unit) {
    var review by remember(panel) { mutableStateOf<PushDevice?>(null) }
    val busy = panel.testing != null
    val selected = review
    fun back() {
        if (selected != null) review = null else if (!busy) close()
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        properties = DialogProperties(decorFitsSystemWindows = false), modifier = Modifier.safeDrawingPadding(),
        title = { Text(stringResource(if (selected == null) R.string.push_devices else R.string.push_review), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (panel.loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth())
            key(selected, panel.notice) {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(account, style = type.titleSmall, color = palette.onSurface)
                    if (selected != null) {
                        PushDetails(selected)
                        Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.push_demo_review else R.string.push_review_hint, selected.id))
                    } else {
                        panel.notice?.let { notice ->
                            val label = when (notice) {
                                PushNotice.Changed -> R.string.push_changed
                                PushNotice.Accepted -> if (LOCAL_WORKSPACES && demo) R.string.push_simulated else R.string.push_accepted
                                PushNotice.Unconfirmed -> R.string.push_unconfirmed
                                PushNotice.Inactive -> R.string.push_inactive
                            }
                            Text(stringResource(label, panel.target ?: 0L), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                                color = if (notice == PushNotice.Unconfirmed || notice == PushNotice.Inactive) palette.error else palette.onSurface)
                        }
                        panel.problem?.let { ProblemText(it) }
                        Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.push_demo else R.string.push_devices_hint), style = type.bodySmall)
                        if (panel.devices?.isEmpty() == true) Text(stringResource(R.string.push_empty))
                        for (device in panel.devices.orEmpty()) {
                            HorizontalDivider(color = palette.outlineVariant)
                            PushDetails(device)
                            if (device.active) ActionButton(stringResource(R.string.push_test, device.id), enabled = !busy,
                                secondary = true) { review = device }
                        }
                    }
                }
            }
        } }, dismissButton = {
            TextButton(::back, enabled = !busy) { Text(stringResource(if (selected == null) R.string.back else R.string.cancel)) }
        }, confirmButton = {
            if (selected == null) TextButton(refresh, enabled = !panel.loading && !busy) { Text(stringResource(R.string.refresh)) }
            else TextButton({ test(panel, selected.id) }) { Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.push_simulate else R.string.send)) }
        })
}

@Composable
private fun PushDetails(device: PushDevice) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.push_device, device.id), style = type.titleMedium, color = palette.onSurface)
        val status = when {
            device.active && device.pending -> R.string.push_updating
            device.active -> R.string.push_ready
            device.pending -> R.string.push_pending
            else -> R.string.push_not_registered
        }
        Text(stringResource(status), style = type.bodyMedium)
        device.updated?.let {
            val date = LocalClock.current.global(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()))
            Text(stringResource(R.string.push_updated, date), style = type.bodySmall)
        }
        device.issue?.let {
            val hint = when (it) {
                PushIssue.UpdateApp -> R.string.push_update_app
                PushIssue.Expired -> R.string.push_expired
                PushIssue.Failed -> R.string.push_failed
            }
            Text(stringResource(hint), color = palette.error, style = type.bodySmall)
        }
    }
}
