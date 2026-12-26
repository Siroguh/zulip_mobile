package chat.zurill.android.account

import android.content.Context
import android.content.Intent
import android.os.PowerManager
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.AlertSettings
import chat.zurill.core.InstantStatus
import chat.zurill.core.PauseState

internal val AlertSettings?.receivingPush get() = this?.instant?.let { it.status != InstantStatus.Removing } == true

internal enum class DirectAlertControl { Hidden, NeedsChecks, Disabled, Start, Stop }

internal fun directAlertControl(settings: AlertSettings?, supported: Boolean, pause: PauseState, allowed: Boolean,
                                active: Boolean) = when {
    active -> DirectAlertControl.Stop
    !supported || settings == null || settings.receivingPush -> DirectAlertControl.Hidden
    settings.checked == null -> DirectAlertControl.NeedsChecks
    settings.busy || !pause.canCheck || !allowed -> DirectAlertControl.Disabled
    else -> DirectAlertControl.Start
}

internal data class DirectAlertStatus(@StringRes val message: Int, val canRetry: Boolean = false)

internal fun directAlertStatus(pause: PauseState, issue: DirectIssue?): DirectAlertStatus {
    if (pause.paused == true) return DirectAlertStatus(R.string.alert_paused)
    return when (issue) {
        null -> DirectAlertStatus(R.string.direct_alert_on)
        DirectIssue.Connection -> DirectAlertStatus(R.string.direct_alert_connection, pause.canCheck)
        DirectIssue.Server -> DirectAlertStatus(R.string.direct_alert_server, pause.canCheck)
        DirectIssue.Expired -> DirectAlertStatus(R.string.direct_alert_expired, pause.canCheck)
        DirectIssue.RateLimit -> DirectAlertStatus(R.string.direct_alert_rate_limit)
        DirectIssue.CheckNetwork -> DirectAlertStatus(R.string.direct_alert_check_network, pause.canCheck)
        DirectIssue.CheckServer -> DirectAlertStatus(R.string.direct_alert_check_server, pause.canCheck)
        DirectIssue.CheckRateLimit -> DirectAlertStatus(R.string.direct_alert_check_rate_limit)
    }
}

@Composable
internal fun DirectAlertHeading() {
    HorizontalDivider(color = palette.outlineVariant)
    Text(stringResource(R.string.direct_alert_title), Modifier.semantics { heading() }, style = type.titleMedium)
}

@Composable
internal fun DirectAlertControls(control: DirectAlertControl, pause: PauseState, issue: DirectIssue?,
                                 start: () -> Boolean, stop: () -> Unit, retry: () -> Unit) {
    if (control == DirectAlertControl.Hidden) return
    DirectAlertHeading()
    val status = Modifier.semantics { liveRegion = LiveRegionMode.Polite }
    if (control == DirectAlertControl.Stop) {
        val current = directAlertStatus(pause, issue)
        Text(stringResource(current.message), status)
        if (pause.paused != true) {
            Text(stringResource(if (issue == null) R.string.direct_alert_fallback else R.string.direct_alert_delayed), style = type.bodySmall)
        }
        if (current.canRetry) ActionButton(stringResource(R.string.direct_alert_retry_now), onClick = retry)
        ActionButton(stringResource(R.string.direct_alert_stop), secondary = true, onClick = stop)
        BatteryOptimization()
    } else {
        Text(stringResource(R.string.direct_alert_description), style = type.bodySmall)
        if (control == DirectAlertControl.NeedsChecks) {
            Text(stringResource(R.string.direct_alert_needs_checks), style = type.bodySmall)
        } else {
            var failed by remember(control) { mutableStateOf(false) }
            if (failed) Text(stringResource(R.string.direct_alert_failed), status, color = palette.error)
            ActionButton(stringResource(R.string.direct_alert_start), enabled = control == DirectAlertControl.Start) {
                failed = !start()
            }
        }
    }
}

private fun Context.batteryExempt() = try {
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName)
} catch (_: RuntimeException) { null }

internal enum class BatteryStatus { Optimized, Requesting, Unchanged, Exempt, Unavailable }

internal fun batteryStatus(exempt: Boolean?, previous: BatteryStatus?) = when (exempt) {
    null -> BatteryStatus.Unavailable
    true -> BatteryStatus.Exempt
    false -> if (previous == BatteryStatus.Requesting || previous == BatteryStatus.Unchanged) BatteryStatus.Unchanged
             else BatteryStatus.Optimized
}

// Only fall back when Android cannot open a screen. A refusal is a completed request.
internal fun openBatterySettings(packageName: String, launch: (String, String?) -> Unit): Boolean {
    val app = "package:$packageName"
    return listOf(
        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to app,
        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS to null,
        Settings.ACTION_APPLICATION_DETAILS_SETTINGS to app,
    ).any { (action, data) ->
        try {
            launch(action, data)
            true
        } catch (_: RuntimeException) { false }
    }
}

@Composable
internal fun BatteryOptimization() {
    val context = LocalContext.current
    var status by remember(context) { mutableStateOf<BatteryStatus?>(null) }
    LifecycleResumeEffect(context) {
        status = batteryStatus(context.batteryExempt(), status)
        onPauseOrDispose { }
    }
    val current = status ?: return
    Text(stringResource(R.string.direct_battery_title), Modifier.semantics { heading() }, style = type.titleSmall)
    val message = when (current) {
        BatteryStatus.Exempt -> R.string.direct_battery_exempt
        BatteryStatus.Unavailable -> R.string.direct_battery_unavailable
        BatteryStatus.Unchanged -> R.string.direct_battery_unchanged
        BatteryStatus.Optimized, BatteryStatus.Requesting -> null
    }
    if (message != null) Text(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite }, style = type.bodySmall)
    if (current != BatteryStatus.Exempt && current != BatteryStatus.Unavailable) {
        Text(stringResource(R.string.direct_battery_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
        ActionButton(stringResource(R.string.direct_battery_request), enabled = current != BatteryStatus.Requesting, secondary = true) {
            val exempt = context.batteryExempt()
            if (exempt != false) status = batteryStatus(exempt, current)
            else {
                val opened = openBatterySettings(context.packageName) { action, data ->
                    context.startActivity(Intent(action, data?.toUri()))
                }
                status = if (opened) BatteryStatus.Requesting else BatteryStatus.Unavailable
            }
        }
    }
}
