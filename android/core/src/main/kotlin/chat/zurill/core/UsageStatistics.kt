package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class UsageChart { Sent, Read, People, Destinations, Clients }
enum class UsagePeriod(val days: Int) { Week(7), Month(30), Year(365), All(Int.MAX_VALUE) }

/** Dates are UTC epoch days. Each count belongs to the interval *ending* at the wire timestamp. */
data class UsageDay(val date: Long, val counts: Map<String, Long>) {
    val total = counts.values.sum()
}
class UsageHistory(val through: Long?, val everyone: List<UsageDay>, val personal: List<UsageDay>?)

class UsageReport(val days: List<UsageDay>, chart: UsageChart) {
    // Active users are snapshots, so summing successive days would count people repeatedly.
    val totals = if (chart == UsageChart.People) days.lastOrNull()?.counts.orEmpty() else buildMap {
        for (day in days) for ((key, count) in day.counts) put(key, (get(key) ?: 0L) + count)
    }
    val series = if (chart == UsageChart.People) listOf("all_time", "_15day", "_1day")
        else totals.keys.sortedByDescending { totals[it] }
    val total = if (chart == UsageChart.People) totals["all_time"] ?: 0L else totals.values.sum()
}

data class UsagePanel(
    val chart: UsageChart = UsageChart.Sent, val period: UsagePeriod = UsagePeriod.Month,
    val personal: Boolean = false, val history: UsageHistory? = null, val report: UsageReport? = null,
    val loading: Boolean = false, val problem: Problem? = null,
    val guests: Int? = null, val storage: Long? = null, val detailsLoading: Boolean = false,
    val showingDetails: Boolean = false, val detailsProblem: Problem? = null,
)

/** One on-demand series per chart while the dialog is open. No account data goes to disk. */
class UsageStatistics internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val allowed: () -> Boolean) {
    private val mutable = MutableStateFlow<UsagePanel?>(null)
    val state = mutable.asStateFlow()
    private val charts = mutableMapOf<UsageChart, UsageHistory>()
    private var request: Job? = null
    private var summary: Job? = null
    private var details: Job? = null

    internal fun open() {
        if (!allowed() || mutable.value != null) return
        mutable.value = UsagePanel()
        select(UsageChart.Sent)
    }

    fun select(chart: UsageChart, refresh: Boolean = false) {
        val panel = mutable.value ?: return
        if (!allowed()) return
        request?.cancel()
        summary?.cancel()
        if (refresh) charts.remove(chart)
        val history = charts[chart]
        mutable.value = panel.copy(chart = chart, personal = panel.personal && chart != UsageChart.People,
            history = history, report = null, problem = null, loading = history == null)
        if (history != null) return summarize()
        request = scope.launch {
            try {
                val data = client.usageHistory(chart)
                ensureActive()
                charts[chart] = data
                mutable.value = mutable.value?.copy(history = data, loading = false)
                summarize()
            } catch (e: ChatFailure) {
                ensureActive()
                fail(e.problem)
            }
        }
    }

    fun filter(period: UsagePeriod, personal: Boolean) {
        val panel = mutable.value ?: return
        if (panel.history == null || personal && panel.history.personal == null) return
        mutable.value = panel.copy(period = period, personal = personal, report = null)
        summarize()
    }

    private fun summarize() {
        val panel = mutable.value ?: return
        val history = panel.history ?: return
        val days = (if (panel.personal) history.personal else history.everyone) ?: return
        val start = (days.size - panel.period.days).coerceAtLeast(0)
        val window = days.subList(start, days.size)
        summary?.cancel()
        if (window.size.toLong() * (window.firstOrNull()?.counts?.size ?: 0) < 10_000) {
            mutable.value = panel.copy(report = UsageReport(window, panel.chart), loading = false)
            return
        }
        mutable.value = panel.copy(loading = true)
        summary = scope.launch {
            val report = withContext(Dispatchers.Default) { UsageReport(window, panel.chart) }
            mutable.value = mutable.value?.copy(report = report, loading = false)
        }
    }

    private fun fail(problem: Problem) {
        if (problem == Problem.Forbidden || problem == Problem.Credentials) {
            close()
            mutable.value = UsagePanel(problem = problem)
        } else mutable.value = mutable.value?.copy(loading = false, problem = problem)
    }

    // These totals use separate endpoints that can return a large directory or upload list.
    // Do not fetch them merely to draw a chart.
    fun loadDetails() {
        val panel = mutable.value ?: return
        if (!allowed() || panel.detailsLoading || panel.problem == Problem.Forbidden || panel.problem == Problem.Credentials) return
        if (!panel.showingDetails && panel.guests != null) {
            mutable.value = panel.copy(showingDetails = true)
            return
        }
        mutable.value = panel.copy(detailsLoading = true, showingDetails = true, detailsProblem = null)
        details = scope.launch {
            try {
                val users = client.organizationUsers()
                val guests = users.count { it.active && !it.deleted && it.role == UserRole.Guest }
                ensureActive()
                val bytes = client.files().organizationBytes
                ensureActive()
                mutable.value = mutable.value?.copy(guests = guests, storage = bytes, detailsLoading = false)
            } catch (e: ChatFailure) {
                ensureActive()
                if (e.problem == Problem.Forbidden || e.problem == Problem.Credentials) fail(e.problem)
                else mutable.value = mutable.value?.copy(detailsLoading = false, detailsProblem = e.problem)
            }
        }
    }

    fun hideDetails() {
        details?.cancel()
        mutable.value = mutable.value?.copy(showingDetails = false, detailsLoading = false, detailsProblem = null)
    }

    fun close() {
        request?.cancel()
        summary?.cancel()
        details?.cancel()
        charts.clear()
        mutable.value = null
    }
}
