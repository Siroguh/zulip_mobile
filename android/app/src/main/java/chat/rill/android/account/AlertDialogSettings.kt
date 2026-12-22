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
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.ZoneId

@Composable
internal fun AlertDialogSettings(account: String, alerts: BackgroundAlerts?, words: AlertWords, supported: Boolean, pushSupported: Boolean,
                                 pause: AlertPause, demo: Boolean, back: () -> Unit) {
    val context = LocalContext.current
    val mode by pause.state.collectAsStateWithLifecycle()
    val actions = rememberCoroutineScope()
    val android = remember(context) { AndroidAlerts(context.applicationContext) }
    val state = alerts?.state?.collectAsStateWithLifecycle()?.value
    val details = state?.details ?: AlertDetails()
    val delivery = alerts.takeUnless { demo }
    val checked = state?.checked
    val instant = state?.instant
    val receiving = instant != null && instant.status != InstantStatus.Removing
    val ready = remember(context, demo) { !demo && PushSync.configured(context) }
    val savedScope = state?.scope ?: AlertScope()
    var scope by remember(alerts, savedScope, checked != null) { mutableStateOf(savedScope) }
    val changing = checked != null && scope != savedScope
    val enabled = state?.busy != true
    var allowed by remember { mutableStateOf(false) }
    var denied by remember { mutableStateOf(false) }
    var sample by remember(alerts) { mutableStateOf(false) }
    var requested by remember(alerts) { mutableStateOf<AlertAction?>(null) }
    var sent by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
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
        if (!allowed || !pause.state.value.canCheck) return
        if (sample) {
            actions.launch {
                sent = runCatching { android.sample(scope.includesChannels, demo, details) }.getOrElse {
                    denied = !android.allowed()
                    failed = !denied
                    false
                }
            }
        } else requested?.let { delivery?.run(it) }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { applyPermission() }
    fun request(action: AlertAction? = null) {
        // A permission result after recreation must never opt into a different alert mode.
        sample = action == null
        requested = action
        sent = false
        failed = false
        if (android.allowed()) applyPermission() else permission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }
    val scroll = rememberScrollState()
    val showDenied = denied || !allowed && (checked != null || receiving)
    val nearInstant = (requested is AlertAction.Instant || receiving) && (pushSupported || instant != null)
    @Composable fun permissionHint() {
        Text(stringResource(R.string.alert_denied), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = palette.error)
    }
    // Keep unsaved choices and scroll position while the account's word editor is open.
    if (words.panel.collectAsStateWithLifecycle().value != null) return
    AlertDialog(onDismissRequest = back, containerColor = palette.surface, modifier = Modifier.safeDrawingPadding(),
        properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(R.string.alert_settings), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(account, style = type.titleSmall, color = palette.onSurface)
            if (mode.paused == true) {
                Text(stringResource(R.string.alert_paused), style = type.titleMedium)
                Text(stringResource(if (LOCAL_WORKSPACES && demo) R.string.alert_pause_demo else R.string.alert_resume_hint), style = type.bodySmall)
                ActionButton(stringResource(R.string.alert_resume), !mode.busy) { pause.set(false) }
            }
            mode.problem?.let {
                ProblemText(it)
                if (mode.paused == null) TextButton(pause::retry) { Text(stringResource(R.string.retry)) }
            }
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (alerts != null) {
                fun change(next: AlertDetails) {
                    sent = false
                    alerts.run(AlertAction.Details(next))
                }
                Text(stringResource(R.string.alert_details), style = type.titleMedium)
                Text(stringResource(R.string.alert_details_hint), style = type.bodySmall)
                Column {
                    Option(details.sender, R.string.alert_sender, enabled) { change(details.copy(sender = it)) }
                    Option(details.destination, R.string.alert_destination, enabled) { change(details.copy(destination = it)) }
                    Option(details.message, R.string.alert_preview, enabled) { change(details.copy(message = it)) }
                }
                HorizontalDivider(color = palette.outlineVariant)
            }
            if (pushSupported || instant != null) {
                Text(stringResource(R.string.instant_alerts), style = type.titleMedium)
                val info = when {
                    LOCAL_WORKSPACES && demo -> R.string.instant_demo
                    instant?.status == InstantStatus.Removing -> R.string.instant_removing
                    !pushSupported -> R.string.instant_unsupported
                    !ready -> R.string.instant_unavailable
                    checked != null -> R.string.instant_switch
                    else -> R.string.instant_description
                }
                Text(stringResource(info), style = type.bodySmall)
                if (state?.registrationRemoved == true) Text(stringResource(R.string.instant_removed),
                    Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                if (showDenied && nearInstant) permissionHint()
                if (instant != null) {
                    Text(stringResource(R.string.push_device, instant.device), style = type.titleSmall)
                    if (receiving) Text(stringResource(when (instant.status) {
                        InstantStatus.Pending -> R.string.push_pending
                        InstantStatus.Active -> R.string.push_ready
                        InstantStatus.UpdateApp -> R.string.instant_update
                        else -> R.string.instant_unconfirmed
                    }), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    instant.lastTest?.let {
                        val date = LocalClock.current.global(Instant.ofEpochSecond(it).atZone(ZoneId.systemDefault()))
                        Text(stringResource(R.string.instant_last_test, date), style = type.bodySmall)
                    }
                }
                if (delivery != null && pushSupported && ready && mode.canCheck && checked == null && instant?.status != InstantStatus.Removing)
                    ActionButton(stringResource(if (receiving) R.string.instant_check else R.string.instant_enable), enabled) {
                        request(instant?.let { AlertAction.CheckRegistration(it.device) } ?: AlertAction.Register)
                    }
                if (delivery != null && instant != null) ActionButton(stringResource(if (receiving) R.string.instant_disable else R.string.instant_retry),
                    enabled, secondary = true) { delivery.run(AlertAction.Unregister(instant.device)) }
                HorizontalDivider(color = palette.outlineVariant)
            }
            state?.problem?.let { ProblemText(it) }
            if (delivery == null) {
                if (LOCAL_WORKSPACES) Text(stringResource(R.string.alert_demo))
            }
            else if (receiving) Text(stringResource(R.string.instant_background), style = type.bodySmall)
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
            }
            if (!receiving && (supported || delivery == null)) {
                Option(scope.words, R.string.alert_include_words, enabled) { scope = scope.copy(words = it); sent = false }
                Column {
                    Text(stringResource(R.string.alert_words_hint), style = type.bodySmall)
                    TextButton(words::open, enabled = enabled) { Text(stringResource(R.string.alert_manage_words)) }
                }
                Option(scope.channels, R.string.alert_channels, enabled) { scope = scope.copy(channels = it); sent = false }
                Text(stringResource(R.string.alert_channels_hint), style = type.bodySmall)
                if (changing) Text(stringResource(R.string.alert_restart), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    style = type.bodySmall)
            }
            if (showDenied && !nearInstant) permissionHint()
            if (sent) Text(stringResource(R.string.alert_sent), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
            if (failed) Text(stringResource(R.string.alert_sample_failed), color = palette.error)
            if (!receiving && mode.canCheck && delivery != null && supported) ActionButton(stringResource(when {
                checked == null -> R.string.alert_enable
                changing -> R.string.alert_update
                else -> R.string.alert_now
            }), enabled) { request(if (checked == null || changing) AlertAction.Configure(scope) else AlertAction.Check) }
            if (mode.canCheck) ActionButton(stringResource(if (receiving) R.string.instant_local_test else R.string.alert_sample_action),
                enabled, secondary = delivery != null) { request() }
            if (delivery != null && checked != null) ActionButton(stringResource(R.string.alert_disable), enabled, secondary = true) {
                sent = false
                delivery.run(AlertAction.Disable)
            }
            TextButton({
                val intent = if (allowed) Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, AndroidAlerts.CHANNEL) else Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                context.startActivity(intent.putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName))
            }) { Text(stringResource(R.string.alert_android_settings)) }
        } }, confirmButton = { TextButton(back) { Text(stringResource(R.string.back)) } })
}
