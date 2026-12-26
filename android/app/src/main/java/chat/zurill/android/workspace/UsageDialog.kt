package chat.zurill.android.workspace

import android.text.format.Formatter
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

private val UsageChart.label get() = when (this) {
    UsageChart.Sent -> R.string.usage_sent
    UsageChart.Read -> R.string.usage_read
    UsageChart.People -> R.string.usage_people
    UsageChart.Destinations -> R.string.usage_destinations
    UsageChart.Clients -> R.string.usage_clients
}

private val UsagePeriod.label get() = when (this) {
    UsagePeriod.Week -> R.string.usage_week
    UsagePeriod.Month -> R.string.usage_month
    UsagePeriod.Year -> R.string.usage_year
    UsagePeriod.All -> R.string.usage_all
}

@Composable
private fun UsageChart.seriesLabel(key: String) = when (this) {
    UsageChart.People -> stringResource(when (key) {
        "_1day" -> R.string.usage_daily_users
        "_15day" -> R.string.usage_active_users
        else -> R.string.usage_total_users
    })
    UsageChart.Sent -> stringResource(if (key == "bot") R.string.usage_bot else R.string.usage_human)
    UsageChart.Read -> stringResource(R.string.usage_read)
    else -> key
}

@Composable
internal fun UsageDialog(panel: UsagePanel, usage: UsageStatistics, organization: String) {
    val chart = panel.chart
    val report = panel.report
    val list = key(chart, panel.period, panel.personal) { rememberLazyListState() }
    val numbers = remember { NumberFormat.getIntegerInstance() }
    val dates = remember { DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM) }
    val times = remember { DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneOffset.UTC) }
    fun refresh() {
        usage.select(chart, refresh = true)
    }
    AlertDialog(onDismissRequest = usage::close, containerColor = palette.surface,
        title = { Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.usage_title), Modifier.weight(1f), style = type.titleLarge)
            if (!panel.loading) Tool(R.drawable.ms_refresh, stringResource(R.string.refresh), ::refresh)
        } },
        text = {
            var selected by remember(chart, panel.personal) { mutableStateOf<String?>(null) }
            val series = selected?.takeIf { report?.totals?.containsKey(it) == true }
            val rows = remember(report, series) { report?.days.orEmpty().asReversed().map { day ->
                val count = when {
                    series != null -> day.counts[series] ?: 0L
                    chart == UsageChart.People -> day.counts["all_time"] ?: 0L
                    else -> day.total
                }
                day.date to count
            } }
            val peak = remember(rows) { rows.maxOfOrNull { it.second }?.coerceAtLeast(1) ?: 1L }
            RefreshList(Modifier.fillMaxWidth().heightIn(max = 540.dp), list, panel.loading, ::refresh) {
                item {
                    Text(organization, style = type.bodyMedium, color = palette.onSurfaceVariant)
                    TopicChoice(chart, UsageChart.entries, { it.label }) { usage.select(it) }
                    if (panel.loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    panel.problem?.let {
                        if (it == Problem.Server) Text(stringResource(R.string.usage_failed)) else ProblemText(it)
                        TextButton(::refresh) { Text(stringResource(R.string.retry)) }
                    }
                    if (report != null && rows.isEmpty()) Text(stringResource(R.string.usage_empty))
                }
                if (report != null && rows.isNotEmpty()) {
                    item {
                        TopicChoice(panel.period, UsagePeriod.entries, { it.label }) { usage.filter(it, panel.personal) }
                        if (panel.history?.personal != null) Option(panel.personal, R.string.usage_mine, true) { usage.filter(panel.period, it) }
                        panel.history?.through?.let {
                            Text(stringResource(R.string.usage_through, times.format(Instant.ofEpochSecond(it))), style = type.bodySmall)
                        }
                        HorizontalDivider(Modifier.padding(vertical = 8.dp), color = palette.outlineVariant)
                        if (chart != UsageChart.People) RuleChoice(stringResource(R.string.usage_total) + " · " + numbers.format(report.total),
                            series == null, true) { selected = null }
                    }
                    if (chart != UsageChart.Read) items(report.series) { name ->
                        RuleChoice(chart.seriesLabel(name) + " · " + numbers.format(report.totals.getValue(name)),
                            name == (series ?: "all_time".takeIf { chart == UsageChart.People }), true) { selected = name }
                    }
                    item {
                        Text(stringResource(R.string.usage_daily), Modifier.padding(vertical = 12.dp), style = type.titleSmall)
                    }
                    items(rows) { (day, count) ->
                        Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) {}.padding(vertical = 6.dp)) {
                            Row {
                                Text(dates.format(LocalDate.ofEpochDay(day)), Modifier.weight(1f), style = type.bodySmall)
                                Text(numbers.format(count), style = type.labelLarge)
                            }
                            Box(Modifier.padding(top = 5.dp).fillMaxWidth().height(5.dp).background(palette.surfaceContainerHighest)) {
                                Box(Modifier.fillMaxHeight().fillMaxWidth(count.toFloat() / peak).background(palette.primary))
                            }
                        }
                    }
                }
            }
        },
        dismissButton = {
            if (panel.problem != Problem.Forbidden && panel.problem != Problem.Credentials)
                TextButton(usage::loadDetails, enabled = !panel.detailsLoading) { Text(stringResource(R.string.usage_details)) }
        },
        confirmButton = { TextButton(usage::close) { Text(stringResource(R.string.close)) } })
    if (panel.showingDetails) {
        AlertDialog(onDismissRequest = usage::hideDetails, containerColor = palette.surface,
            title = { Text(stringResource(R.string.usage_details), style = type.titleLarge) },
            text = { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (panel.detailsLoading) LinearProgressIndicator(Modifier.fillMaxWidth())
                panel.detailsProblem?.let { ProblemText(it) }
                panel.guests?.let { Text(stringResource(R.string.usage_guests, it)) }
                if (panel.guests != null) Text(panel.storage?.let {
                    stringResource(R.string.uploads_org_total, Formatter.formatShortFileSize(LocalContext.current, it))
                } ?: stringResource(R.string.usage_storage_missing))
            } },
            dismissButton = { TextButton(usage::loadDetails, enabled = !panel.detailsLoading) { Text(stringResource(R.string.refresh)) } },
            confirmButton = { TextButton(usage::hideDetails) { Text(stringResource(R.string.back)) } })
    }
}
