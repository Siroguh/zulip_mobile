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

@Composable
internal fun ChannelPreferences(panel: ChannelPanel.Options, preferences: PreferenceState, enabled: Boolean, change: (ChannelOptions) -> Unit) {
    val input = panel.input
    val original = panel.original.options
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Text("#${panel.original.channel.name}", style = type.titleSmall)
        Option(input.pinned, R.string.pin_channel, enabled) { change(input.copy(pinned = it)) }
        Option(input.muted, R.string.mute_channel, enabled) { change(input.copy(muted = it)) }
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
        ChannelAlert.entries.forEach { alert ->
            val (label, key) = when (alert) {
                ChannelAlert.Desktop -> R.string.desktop_notifications to Preference.ChannelDesktop
                ChannelAlert.Sound -> R.string.audible_notifications to Preference.ChannelSound
                ChannelAlert.Push -> R.string.push_notifications to Preference.ChannelPush
                ChannelAlert.Email -> R.string.email_notifications to Preference.ChannelEmail
                ChannelAlert.Wildcard -> R.string.wildcard_notifications to Preference.ChannelWildcard
            }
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
                        for ((value, text) in values) if (value != null || alert !in original.alerts) {
                            DropdownMenuItem(text = { Text(stringResource(text)) }, onClick = {
                                expanded = false
                                val next = if (value == null) input.alerts - alert else input.alerts + (alert to value)
                                change(input.copy(alerts = next))
                            })
                        }
                    }
                }
            }
        }
    }
}
