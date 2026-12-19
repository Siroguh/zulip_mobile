package chat.rill.android.workspace

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*

@Composable
internal fun ChannelColor(options: ChannelOptions) {
    if (options.validColor) Box(Modifier.size(14.dp).background(Color(android.graphics.Color.parseColor(options.color)), CircleShape)
        .border(1.dp, palette.outline, CircleShape))
}

internal val ChannelAlert.label get() = when (this) {
    ChannelAlert.Desktop -> R.string.desktop_notifications
    ChannelAlert.Sound -> R.string.audible_notifications
    ChannelAlert.Push -> R.string.push_notifications
    ChannelAlert.Email -> R.string.email_notifications
    ChannelAlert.Wildcard -> R.string.wildcard_notifications
}

@Composable
internal fun ChannelPreferences(panel: ChannelPanel.Options, preferences: PreferenceState, alertsOnly: Boolean, enabled: Boolean,
                                change: (ChannelOptions) -> Unit, reset: (ChannelPanel.Options, Map<ChannelAlert, Boolean>) -> Unit) {
    val input = panel.input
    val original = panel.original.options
    val defaults = preferences.channelDefaults
    var review by remember(panel, defaults) { mutableStateOf(false) }
    if (review) AlertDialog(onDismissRequest = { review = false }, containerColor = palette.surface,
        title = { Text(stringResource(R.string.reset_channel_title, panel.original.channel.name), style = type.titleLarge) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.reset_channel_note))
            if (input.muted || original.muted) Text(stringResource(R.string.reset_unmute), style = type.titleSmall)
            for ((alert, value) in defaults) if (alert in original.alerts || alert in input.alerts) {
                Text(stringResource(R.string.channel_setting_value, stringResource(alert.label),
                    stringResource(if (value) R.string.enabled else R.string.disabled)), style = type.bodyMedium)
            }
        } }, confirmButton = { TextButton({ review = false; reset(panel, defaults) }) { Text(stringResource(R.string.use_current_defaults)) } },
        dismissButton = { TextButton({ review = false }) { Text(stringResource(R.string.cancel)) } })
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("#${panel.original.channel.name}", style = type.titleSmall)
        if (!alertsOnly) Option(input.pinned, R.string.pin_channel, enabled) { change(input.copy(pinned = it)) }
        Option(input.muted, R.string.mute_channel, enabled) { change(input.copy(muted = it)) }
        if (!alertsOnly) {
            preferences.topicOrder?.let { default ->
                SelectSetting(R.string.topic_order, input.topicOrder, listOf(null) + Setting.TopicOrder.entries, enabled, { order ->
                    if (order == null) stringResource(R.string.topic_order_default, stringResource(default.label))
                    else stringResource(order.label)
                }) { change(input.copy(topicOrder = it)) }
            }
            Field(input.color, { change(input.copy(color = it.trim())) }, "#3a5bf6", label = stringResource(R.string.channel_color),
                enabled = enabled) { Box(Modifier.padding(end = 16.dp)) { ChannelColor(input) } }
            if (input.color != original.color && !input.validColor) {
                Text(stringResource(R.string.invalid_color), color = palette.error, style = type.bodySmall)
            }
            HorizontalDivider(Modifier.padding(vertical = 14.dp), color = palette.outlineVariant)
            Text(stringResource(R.string.channel_alerts), style = type.titleSmall)
        }
        if (input.muted) Text(stringResource(R.string.muted_channel_alerts), style = type.bodySmall)
        ChannelAlert.entries.forEach { alert ->
            val label = alert.label
            val key = alert.preference
            if (preferences.notifications?.supports(key) == false) return@forEach
            val inherited = when (preferences.enabled(key)) {
                true -> R.string.inherited_on
                false -> R.string.inherited_off
                null -> R.string.inherited
            }
            var expanded by remember { mutableStateOf(false) }
            val values = listOf(null to inherited, true to R.string.enabled, false to R.string.disabled)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(enabled) { expanded = true },
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(label), Modifier.weight(1f), style = type.bodyMedium)
                Box {
                    Text(stringResource(values.first { it.first == input.alerts[alert] }.second),
                        style = type.labelMedium, color = palette.primary)
                    DropdownMenu(expanded, { expanded = false }, containerColor = palette.surface) {
                        for ((value, text) in values) {
                            val match = value == null && alert in original.alerts
                            if (match && alert !in defaults) continue
                            DropdownMenuItem(text = { Text(if (match) stringResource(R.string.match_default,
                                stringResource(if (defaults[alert] == true) R.string.enabled else R.string.disabled)) else stringResource(text)) }, onClick = {
                                expanded = false
                                val chosen = if (match) defaults[alert] else value
                                val next = if (chosen == null) input.alerts - alert else input.alerts + (alert to chosen)
                                change(input.copy(alerts = next))
                            })
                        }
                    }
                }
            }
        }
        if (input.resetNotifications(original, defaults) != input) {
            TextButton({ review = true }, enabled = enabled) { Text(stringResource(R.string.reset_channel_alerts)) }
        } else if (panel.reset != null && panel.valid) Text(stringResource(R.string.reset_staged), style = type.bodySmall)
    }
}
