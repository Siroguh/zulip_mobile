package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable internal data class DemoModeration(@SerialName("server_report_message_types") val types: List<ReportType>)

internal fun demoUsage(text: String): Map<String, UsageHistory> {
    val charts = json.decodeFromString<Map<String, ChartData>>(text)
    return UsageChart.entries.associate { it.wireName to charts.getValue(it.wireName).history(it) }
}

internal class DemoViews(load: (String) -> String) : ViewClient {
    private var items = json.decodeFromString<ViewList>(load("navigation-views.json")).items.map(ViewWire::view)
    override suspend fun views() = items
    override suspend fun saveView(before: NavigationView?, after: NavigationView) {
        if (before == null && items.any { it.fragment == after.fragment }) throw ChatFailure(Problem.Server)
        items = items.filterNot { it.fragment == after.fragment } + after
    }
    override suspend fun removeView(fragment: String) { items = items.filterNot { it.fragment == fragment } }
}

/** Local, deliberately fixed example. Demo instructions never leave the device. */
fun demoWriter(): WriterStorage {
    val service = object : WritingService {
        override suspend fun pair(link: String, workspace: WriterWorkspace): WriterConnection = error("Demo is already connected")
        override suspend fun version(connection: WriterConnection): String = error("No demo server")
        override suspend fun submit(connection: WriterConnection, request: WritingRequest) = Unit
        override suspend fun answer(connection: WriterConnection, request: WritingRequest): String {
            kotlinx.coroutines.delay(3000)
            return "Thanks for the update! I’ll review the changes this afternoon."
        }
        override suspend fun answerWithFiles(connection: WriterConnection, request: WritingRequest) =
            WritingAnswer(answer(connection, request), request.inputs)
    }
    return WriterStorage(service, WriterConnection("Demo", "", checkNotNull(WriterWorkspace.from("demo")))) { _, _ -> }
}
