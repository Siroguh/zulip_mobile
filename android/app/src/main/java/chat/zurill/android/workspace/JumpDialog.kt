package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.Action
import java.time.*
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun MessageDatePicker(initial: LocalDate?, close: () -> Unit, choose: (LocalDate) -> Unit) {
    // The Material picker represents a calendar day as midnight UTC, regardless of zone.
    val today = LocalDate.now()
    val end = today.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
    val allowed = remember(end) { object : SelectableDates {
        override fun isSelectableDate(utcTimeMillis: Long) = utcTimeMillis <= end
    } }
    val start = initial?.takeIf { it.year >= 1900 && it <= today } ?: today
    val picker = rememberDatePickerState(initialSelectedDateMillis = start.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli(),
        selectableDates = allowed, yearRange = 1900..today.year)
    val selected = picker.selectedDateMillis
    DatePickerDialog(onDismissRequest = close, colors = DatePickerDefaults.colors(containerColor = palette.surface),
        confirmButton = { TextButton({ selected?.let { choose(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } },
            enabled = selected != null) { Text(stringResource(R.string.done)) } },
        dismissButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } }) {
        DatePicker(picker, modifier = Modifier.verticalScroll(rememberScrollState()),
            colors = DatePickerDefaults.colors(containerColor = palette.surface))
    }
}

@Composable
internal fun JumpDialog(unread: Boolean, dates: Boolean, close: () -> Unit, dispatch: (Action) -> Unit) {
    val zone = ZoneId.systemDefault()
    val today = LocalDate.now(zone)
    val format = DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
    var calendar by remember { mutableStateOf(false) }
    fun jump(action: Action) {
        close()
        dispatch(action)
    }
    fun date(day: LocalDate) = jump(Action.JumpToDate(day.atStartOfDay(zone).toEpochSecond()))
    if (calendar) {
        MessageDatePicker(today, { calendar = false }, ::date)
        return
    }
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.jump_to), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
            @Composable fun choice(label: Int, day: LocalDate? = null, select: () -> Unit) {
                Row(Modifier.fillMaxWidth().clickable(onClick = select).heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(label), Modifier.weight(1f), color = palette.onSurface, style = type.titleSmall)
                    if (day != null) Text(format.format(day), style = type.bodySmall, color = palette.onSurfaceVariant)
                }
            }
            if (unread) choice(R.string.first_unread) { jump(Action.FirstUnread) }
            choice(R.string.oldest_message) { jump(Action.JumpBoundary(oldest = true)) }
            choice(R.string.newest_message) { jump(Action.JumpBoundary(oldest = false)) }
            if (dates) {
                HorizontalDivider(color = palette.outlineVariant)
                Text(stringResource(R.string.date_jump_hint, zone.id), Modifier.padding(vertical = 12.dp), style = type.bodySmall)
                for ((label, day) in listOf(R.string.today to today, R.string.yesterday to today.minusDays(1),
                    R.string.week_ago to today.minusWeeks(1), R.string.month_ago to today.minusMonths(1))) {
                    choice(label, day) { date(day) }
                }
                choice(R.string.choose_date) { calendar = true }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.cancel)) } })
}
