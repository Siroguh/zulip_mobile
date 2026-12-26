package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

private fun JsonElement?.text() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
private fun JsonObject.index(name: String) = number(name)?.takeIf { it in 0..1000 }?.toInt()

private fun JsonObject.update(): WidgetAction? {
    val key = get("key").text()
    return when (string("type")) {
        "new_option" -> WidgetAction.Add(WidgetKind.Poll, index("idx") ?: return null, get("option").text() ?: return null)
        "new_task" -> WidgetAction.Add(WidgetKind.Tasks, index("key") ?: return null, get("task").text() ?: return null,
            get("desc").text() ?: return null, (get("completed") as? JsonPrimitive)?.booleanOrNull ?: return null)
        "question" -> WidgetAction.Rename(WidgetKind.Poll, get("question").text() ?: return null)
        "new_task_list_title" -> WidgetAction.Rename(WidgetKind.Tasks, get("title").text() ?: return null)
        "strike" -> WidgetAction.Strike(key ?: return null)
        "vote" -> WidgetAction.Vote(key ?: return null, when (number("vote")) { 1L -> true; -1L -> false; else -> return null })
        else -> null
    }
}

private fun JsonObject.payload(): JsonObject? {
    val raw = get("content").text() ?: return null
    return try { json.parseToJsonElement(raw) as? JsonObject } catch (_: IllegalArgumentException) { null }
}

internal fun WireMessage.widget(): MessageWidget? {
    if (submessages.isEmpty()) return null
    val ordered = submessages.filter { it.string("msg_type") == "widget" && it.number("id") != null && it.number("message_id") == id }
        .sortedBy { it.number("id") }.distinctBy { it.number("id") }
    val first = ordered.firstOrNull()?.takeIf { it.number("sender_id") == senderId }?.payload() ?: return null
    val data = first["extra_data"] as? JsonObject
    val builder = when (first.string("widget_type")) {
        "poll" -> WidgetBuilder(WidgetKind.Poll, data?.get("question").text().orEmpty()).also { builder ->
            (data?.get("options") as? JsonArray)?.forEachIndexed { index, item -> item.text()?.let { builder.initial(index, it) } }
        }
        "todo" -> WidgetBuilder(WidgetKind.Tasks, data?.get("task_list_title").text().orEmpty()).also { builder ->
            (data?.get("tasks") as? JsonArray)?.forEachIndexed { index, entry ->
                val item = entry as? JsonObject ?: return@forEachIndexed
                builder.initial(index, item["task"].text() ?: return@forEachIndexed, item["desc"].text().orEmpty())
            }
        }
        else -> return null
    }
    for (event in ordered.drop(1)) {
        val user = event.number("sender_id") ?: continue
        val action = event.payload()?.update() ?: continue
        builder.apply(action, user, senderId)
    }
    return builder.build()
}

internal fun WidgetAction.content() = buildJsonObject {
    when (val action = this@content) {
        is WidgetAction.Vote -> { put("type", "vote"); put("key", action.key); put("vote", if (action.add) 1 else -1) }
        is WidgetAction.Strike -> { put("type", "strike"); put("key", action.key) }
        is WidgetAction.Rename -> if (action.kind == WidgetKind.Poll) {
            put("type", "question"); put("question", action.title)
        } else {
            put("type", "new_task_list_title"); put("title", action.title)
        }
        is WidgetAction.Add -> if (action.kind == WidgetKind.Poll) {
            put("type", "new_option"); put("idx", action.index); put("option", action.label)
        } else {
            put("type", "new_task"); put("key", action.index); put("task", action.label)
            put("desc", action.description); put("completed", action.completed)
        }
    }
}
