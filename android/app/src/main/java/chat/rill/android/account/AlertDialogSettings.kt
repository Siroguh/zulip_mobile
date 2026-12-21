package chat.rill.android.account

import android.Manifest
import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.android.workspace.LocalClock
import chat.rill.android.workspace.Option
import chat.rill.core.*
import java.time.Instant
import java.time.ZoneId

@Composable
internal fun AlertDialogSettings(account: String, alerts: BackgroundAlerts?, supported: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val android = remember(context) { AndroidAlerts(context.applicationContext) }
    val state = alerts?.state?.collectAsStateWithLifecycle()?.value
    val checked = state?.checked
    val savedChannels = state?.channels == true
    var channels by remember(alerts, savedChannels, checked != null) { mutableStateOf(savedChannels) }
    val changing = checked != null && channels != savedChannels
    val enabled = state?.busy != true
    var allowed by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var sample by remember { mutableStateOf(false) }
    var sent by remember { mutableStateOf(false) }
    LaunchedEffect(alerts) { alerts?.run(AlertAction.Load) }
    LifecycleResumeEffect(alerts) {
        android.channel()
        allowed = android.allowed()
        if (allowed) denied = false
        onPauseOrDispose { }
    }
    fun applyPermission() {
        allowed = android.allowed()
        denied = !allowed
        if (!allowed) return
        if (sample) {
            sent = runCatching { android.sample(channels) }.isSuccess
            denied = !sent
        } else alerts?.run(if (checked == null || changing) AlertAction.Configure(channels) else AlertAction.Check)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { applyPermission() }
    fun request(test: Boolean) {
        sample = test
        sent = false
        if (android.allowed()) applyPermission() else permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    AlertDialog(onDismissRequest = back, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.alert_settings), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(account, style = type.titleSmall, color = palette.onSurface)
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (alerts == null) Text(stringResource(R.string.alert_demo))
            else {
                Text(stringResource(if (checked == null) R.string.alert_off else R.string.alert_on), style = type.titleMedium)
                if (checked != null) {
                    val date = LocalClock.current.global(Instant.ofEpochMilli(checked).atZone(ZoneId.systemDefault()))
                    Text(stringResource(R.string.alert_checked, date), style = type.bodySmall)
                }
                if (supported) {
                    Text(stringResource(R.string.alert_description))
                    Text(stringResource(R.string.alert_interval), style = type.bodySmall)
                } else Text(stringResource(R.string.alert_unavailable))
                state?.problem?.let { ProblemText(it) }
            }
            if (supported || alerts == null) {
                Option(channels, R.string.alert_channels, enabled) { channels = it; sent = false }
                Text(stringResource(R.string.alert_channels_hint), style = type.bodySmall)
                if (changing) Text(stringResource(R.string.alert_restart), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = type.bodySmall)
            }
            if (denied || !allowed && checked != null) Text(stringResource(R.string.alert_denied), color = palette.error)
            if (sent) Text(stringResource(R.string.alert_sent), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (alerts != null && supported) ActionButton(stringResource(when {
                checked == null -> R.string.alert_enable
                changing -> R.string.alert_update
                else -> R.string.alert_now
            }), enabled) { request(false) }
            ActionButton(stringResource(R.string.alert_sample_action), enabled, secondary = alerts != null) { request(true) }
            if (alerts != null && checked != null) ActionButton(stringResource(R.string.alert_disable), enabled, secondary = true) {
                sent = false
                alerts.run(AlertAction.Disable)
            }
            TextButton({
                val intent = if (allowed) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, AndroidAlerts.CHANNEL) else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text(stringResource(R.string.alert_android_settings)) }
        } }, confirmButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
}
