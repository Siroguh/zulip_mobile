package chat.rill.android.workspace

import android.text.format.DateFormat
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlinx.coroutines.delay

internal class ClockFormat(val use24: Boolean, private val locale: Locale) {
    private fun pattern(skeleton: String): DateTimeFormatter {
        // Some Android locales return ICU day-period letters unsupported by java.time.
        return try {
            DateTimeFormatter.ofPattern(DateFormat.getBestDateTimePattern(locale, skeleton), locale)
        } catch (_: IllegalArgumentException) {
            val seconds = if ('s' in skeleton) ":ss" else ""
            DateTimeFormatter.ofPattern(if (use24) "HH:mm$seconds" else "h:mm$seconds a", locale)
        }
    }
    val time: DateTimeFormatter = pattern(if (use24) "Hm" else "hm")
    private val precise = pattern(if (use24) "Hms" else "hms")
    private val date = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).withLocale(locale)
    private val shortDate = DateTimeFormatter.ofLocalizedDate(FormatStyle.SHORT).withLocale(locale)

    fun label(value: ZonedDateTime, full: Boolean): String {
        if (value.toLocalDate() == LocalDate.now(value.zone)) return time.format(value)
        return if (full) "${shortDate.format(value)} · ${time.format(value)}" else shortDate.format(value)
    }

    fun global(value: ZonedDateTime) = "${date.format(value)} · ${time.format(value)}"
    fun day(value: LocalDate): String = date.format(value)
    fun exact(timestamp: Long): String {
        val value = Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault())
        return "${date.format(value)}\n${precise.format(value)} UTC${value.offset.id.removeSuffix("Z")}"
    }
}

internal val LocalClock = compositionLocalOf<ClockFormat> { error("No workspace") }

@Composable
internal fun rememberClock(state: PreferenceState): ClockFormat {
    val locale = LocalConfiguration.current.locales[0]
    val use24 = state.enabled(Preference.Clock24) ?: DateFormat.is24HourFormat(LocalContext.current)
    return remember(use24, locale) { ClockFormat(use24, locale) }
}

@Composable
internal fun timeLabel(timestamp: Long, full: Boolean = false) =
    LocalClock.current.label(Instant.ofEpochSecond(timestamp).atZone(ZoneId.systemDefault()), full)

@Composable
private fun currentMinute(): Instant {
    val now by produceState(Instant.now()) {
        while (true) {
            delay(60_000L - System.currentTimeMillis() % 60_000)
            value = Instant.now()
        }
    }
    return now
}

@Composable
internal fun TimeSettings(state: PreferenceState, set: (Preference, Setting) -> Unit, close: () -> Unit) {
    val clock = LocalClock.current
    val device = ZoneId.systemDefault()
    val now = currentMinute()
    val zone = state.profileZone
    var selected by remember(zone) { mutableStateOf<String?>(null) }
    val enabled = state.saving == null
    fun back() {
        if (enabled) {
            if (selected == null) close() else selected = null
        }
    }
    AlertDialog(onDismissRequest = ::back, containerColor = palette.surface,
        modifier = Modifier.safeDrawingPadding(), properties = DialogProperties(decorFitsSystemWindows = false),
        title = { Text(stringResource(if (selected == null) R.string.time_settings else R.string.profile_zone), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth()) {
            if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (state.failed in listOf(Preference.ProfileZone, Preference.Clock24, Preference.SuggestZone)) {
                state.problem?.let { ProblemText(it) }
            }
            val choice = selected
            if (choice != null) ZonePicker(choice, device, now, enabled) { selected = it }
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (state.values.isEmpty()) Text(stringResource(R.string.settings_unavailable))
                Text(stringResource(R.string.device_time, clock.time.format(now.atZone(device)), device.id), style = type.bodyMedium)
                state.enabled(Preference.Clock24)?.let { value ->
                    Option(value, R.string.use_clock24, enabled) { set(Preference.Clock24, Setting.Toggle(it)) }
                }
                if (zone != null) {
                    val profile = remember(zone) { runCatching { ZoneId.of(zone) }.getOrNull() }
                    HorizontalDivider(color = palette.outlineVariant)
                    Row(Modifier.fillMaxWidth().clickable(enabled) { selected = zone }.heightIn(min = 60.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.profile_zone), style = type.titleSmall)
                            Text(if (profile == null) zone.ifBlank { stringResource(R.string.select_option) }
                                else "${clock.time.format(now.atZone(profile))} · $zone", style = type.bodyMedium)
                        }
                        Symbol(R.drawable.ms_chevron_right)
                    }
                    Text(stringResource(R.string.zone_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
                    val suggest = state.enabled(Preference.SuggestZone)
                    if (suggest == true && device.rules.getOffset(now) != profile?.rules?.getOffset(now) && device.id in ZoneId.getAvailableZoneIds()) {
                        TextButton({ selected = device.id }, enabled = enabled) { Text(stringResource(R.string.use_device_zone, device.id)) }
                    }
                    if (suggest != null) Option(suggest, R.string.suggest_zone, enabled) { set(Preference.SuggestZone, Setting.Toggle(it)) }
                }
                Text(stringResource(R.string.account_settings_hint), style = type.bodySmall, color = palette.onSurfaceVariant)
            }
        } }, confirmButton = {
            val choice = selected
            if (choice == null) TextButton(::back, enabled = enabled) { Text(stringResource(R.string.close)) }
            else TextButton({ set(Preference.ProfileZone, Setting.TimeZone(choice)) }, enabled = enabled && choice != zone) {
                Text(stringResource(R.string.save))
            }
        }, dismissButton = {
            if (selected != null) TextButton(::back, enabled = enabled) { Text(stringResource(R.string.cancel)) }
        })
}

@Composable
private fun ZonePicker(selected: String, device: ZoneId, now: Instant, enabled: Boolean, select: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val zones = remember(device) {
        ZoneId.getAvailableZoneIds().sortedWith(compareBy<String> { it != device.id }.thenBy { it != selected }.thenBy { it })
    }
    val results = remember(query, zones) { zones.filter { it.contains(query.trim().replace(' ', '_'), true) } }
    val clock = LocalClock.current
    Field(query, { query = it }, stringResource(R.string.zone_search), icon = R.drawable.ms_search, enabled = enabled,
        trailing = { if (query.isNotEmpty()) Tool(R.drawable.ms_close, stringResource(R.string.clear_search)) { query = "" } })
    if (selected.isNotBlank()) Text(selected, Modifier.padding(vertical = 8.dp), style = type.labelMedium)
    if (results.isEmpty()) Text(stringResource(R.string.no_matches))
    key(query) {
        LazyColumn(Modifier.heightIn(max = 360.dp).selectableGroup()) {
            items(results, key = { it }) { id ->
                val local = now.atZone(ZoneId.of(id))
                HorizontalDivider(color = palette.outlineVariant)
                Row(Modifier.fillMaxWidth().selectable(id == selected, enabled, Role.RadioButton) { select(id) }.heightIn(min = 60.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    RadioButton(id == selected, null, enabled = enabled)
                    Column {
                        Text(id, style = type.bodyMedium)
                        Text("${clock.time.format(local)} · UTC${local.offset.id.removeSuffix("Z")}", style = type.bodySmall,
                            color = palette.onSurfaceVariant)
                    }
                }
            }
        }
    }
}
