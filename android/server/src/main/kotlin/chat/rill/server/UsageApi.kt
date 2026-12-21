package chat.rill.server

import chat.rill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

internal val UsageChart.wireName get() = when (this) {
    UsageChart.Sent -> "messages_sent_over_time"
    UsageChart.Read -> "messages_read_over_time"
    UsageChart.People -> "number_of_humans"
    UsageChart.Destinations -> "messages_sent_by_message_type"
    UsageChart.Clients -> "messages_sent_by_client"
}

@Serializable
private class ChartData(val result: String, val frequency: String, @SerialName("end_times") val ends: LongArray,
                        val everyone: Map<String, LongArray>, val user: Map<String, LongArray>? = null) {
    fun history(chart: UsageChart): UsageHistory {
        fun checkData(valid: Boolean) { if (!valid) throw ChatFailure(Problem.Server) }
        val hourly = chart == UsageChart.Sent || chart == UsageChart.Read
        val step = if (hourly) 3600L else 86400L
        checkData(result == "success" && frequency == (if (hourly) "hour" else "day"))
        checkData(ends.size <= 500_000 && ends.indices.all { i ->
            ends[i] in 1..253402300799L && ends[i] % step == 0L && (i == 0 || ends[i] - ends[i - 1] == step)
        })
        val required = when (chart) {
            UsageChart.Sent -> setOf("human", "bot")
            UsageChart.Read -> setOf("read")
            UsageChart.People -> setOf("_1day", "_15day", "all_time")
            else -> null // The server localizes message types and supplies client names.
        }
        fun days(data: Map<String, LongArray>): List<UsageDay> {
            checkData(required == null || data.keys == required)
            checkData(data.size <= 2048 && data.size.toLong() * ends.size <= 2_000_000 && data.all { (name, counts) ->
                name.isNotBlank() && name.length <= 512 && name.none(Char::isISOControl) && counts.size == ends.size
            })
            var total = 0L
            return buildList {
                var start = 0
                while (start < ends.size) {
                    // A midnight end belongs to the previous day, including for hourly points.
                    val date = (ends[start] - 1) / 86400
                    var end = start + 1
                    while (end < ends.size && (ends[end] - 1) / 86400 == date) end++
                    val counts = data.mapValues { (_, values) ->
                        var sum = 0L
                        for (i in start until end) {
                            val count = values[i]
                            checkData(count in 0..(Long.MAX_VALUE - total))
                            total += count
                            sum += count
                        }
                        sum
                    }
                    add(UsageDay(date, counts))
                    start = end
                }
            }
        }
        checkData((user == null) == (chart == UsageChart.People))
        return UsageHistory(ends.lastOrNull(), days(everyone), user?.let(::days))
    }
}

internal suspend fun Api.usageHistory(chart: UsageChart) = withContext(Dispatchers.Default) {
    get<ChartData>("analytics/chart_data", mapOf("chart_name" to chart.wireName)).history(chart)
}

internal fun demoUsage(text: String): Map<String, UsageHistory> {
    val charts = json.decodeFromString<Map<String, ChartData>>(text)
    return UsageChart.entries.associate { it.wireName to charts.getValue(it.wireName).history(it) }
}
