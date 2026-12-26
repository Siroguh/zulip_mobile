package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun retentionLabel(value: MessageRetention, policy: RetentionPolicy?): String = when (value) {
    MessageRetention.Inherit -> if (policy == null) stringResource(R.string.organization_default)
        else stringResource(R.string.retention_inherit, retentionLabel(policy.organization, null))
    MessageRetention.Forever -> stringResource(R.string.retention_forever)
    is MessageRetention.Days -> pluralStringResource(R.plurals.retention_days, value.count, value.count)
}

private enum class Period { Inherit, Forever, Days }

@Composable
internal fun RetentionRow(value: MessageRetention, policy: RetentionPolicy?, editable: Boolean, enabled: Boolean, edit: () -> Unit) {
    val action = if (editable) Modifier.clickable(enabled, role = Role.Button, onClick = edit) else Modifier
    Row(Modifier.fillMaxWidth().then(action).heightIn(min = 56.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(stringResource(R.string.message_retention), style = type.titleSmall)
            Text(retentionLabel(value, policy), style = type.bodyMedium)
        }
        if (editable) Symbol(R.drawable.ms_chevron_right)
    }
}

@Composable
internal fun RetentionEditor(value: MessageRetention, policy: RetentionPolicy, enabled: Boolean, problem: Problem?,
                             channel: Channel?, cancel: () -> Unit, organization: String? = null, save: (MessageRetention) -> Unit) {
    val creating = channel == null && organization == null
    var period by remember { mutableStateOf(when (value) {
        MessageRetention.Inherit -> Period.Inherit
        MessageRetention.Forever -> Period.Forever
        is MessageRetention.Days -> Period.Days
    }) }
    var days by remember { mutableStateOf((value as? MessageRetention.Days)?.count?.toString().orEmpty()) }
    val next = when (period) {
        Period.Inherit -> MessageRetention.Inherit
        Period.Forever -> MessageRetention.Forever
        Period.Days -> days.toIntOrNull()?.takeIf { it > 0 }?.let { MessageRetention.Days(it) }
    }
    var reviewing by remember { mutableStateOf(false) }
    val shorter = next != null && policy.shortens(value, next)
    fun back() {
        if (!enabled) return
        if (reviewing) reviewing = false else cancel()
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (reviewing) R.string.review_retention else R.string.message_retention), style = type.titleLarge) },
        text = { key(reviewing) { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (channel != null) Text("#${channel.name}", style = type.titleMedium)
            if (organization != null) {
                Text(organization, style = type.titleMedium)
                Text(stringResource(R.string.organization_retention_scope), style = type.bodySmall)
            }
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (reviewing && next != null) {
                problem?.let { ProblemText(it) }
                Text(stringResource(R.string.retention_before, retentionLabel(value, policy)))
                Text(stringResource(R.string.retention_after, retentionLabel(next, policy)), style = type.titleSmall)
                if (shorter) Text(stringResource(R.string.retention_warning), color = palette.error)
                else Text(stringResource(R.string.retention_recovery))
            } else {
                val choices = if (organization == null) Period.entries else listOf(Period.Forever, Period.Days)
                SelectSetting(R.string.keep_messages, period, choices, enabled, { choice -> when (choice) {
                    Period.Inherit -> retentionLabel(MessageRetention.Inherit, policy)
                    Period.Forever -> stringResource(R.string.retention_forever)
                    Period.Days -> stringResource(R.string.retention_custom)
                } }) { period = it }
                if (period == Period.Days) {
                    Field(days, { days = it }, stringResource(R.string.retention_count), keyboard = KeyboardOptions(keyboardType = KeyboardType.Number))
                    if (next == null && days.isNotEmpty()) Text(stringResource(R.string.retention_invalid), color = palette.error)
                }
                Text(stringResource(if (organization == null) R.string.retention_note else R.string.organization_cleanup),
                    style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        } } }, confirmButton = {
            TextButton({
                if (!creating && !reviewing) reviewing = true else next?.let(save)
            }, enabled = enabled && next != null && next != value) {
                Text(stringResource(when {
                    creating -> R.string.done
                    !reviewing -> R.string.review_retention
                    else -> R.string.save
                }), color = if (reviewing && shorter && enabled) palette.error else LocalContentColor.current)
            }
        }, dismissButton = { TextButton(::back, enabled = enabled) { Text(stringResource(if (reviewing) R.string.back else R.string.cancel)) } })
}
