package chat.rill.server

import chat.rill.core.CustomEmoji
import kotlinx.serialization.json.*

internal fun JsonObject.customEmoji(): Map<String, CustomEmoji> = buildMap {
    for ((id, item) in this@customEmoji) {
        val row = item as? JsonObject ?: continue
        if (row.string("id") != id || id.toLongOrNull() == null) continue
        val name = row.string("name") ?: continue
        val source = row.string("source_url") ?: continue
        val inactive = (row["deactivated"] as? JsonPrimitive)?.booleanOrNull ?: continue
        put(id, CustomEmoji(id, name, source, row.string("still_url"), inactive, row.number("author_id")))
    }
}

/** An event batch can deactivate an image and immediately reuse its name. Apply it in wire order. */
internal fun Map<String, CustomEmoji>.updatedEmoji(events: List<JsonObject>): Map<String, CustomEmoji> {
    val result = toMutableMap()
    for (event in events) {
        when (event.string("op")) {
            "update" -> {
                val snapshot = event["realm_emoji"] as? JsonObject ?: continue
                result.clear()
                result.putAll(snapshot.customEmoji())
            }
            "add" -> {
                val item = event["emoji"] as? JsonObject ?: continue
                val id = item.string("id") ?: continue
                result.putAll(JsonObject(mapOf(id to item)).customEmoji())
            }
            "update_one" -> {
                val id = event.string("emoji_id") ?: continue
                val item = result[id] ?: continue
                val data = event["data"] as? JsonObject ?: continue
                val inactive = (data["deactivated"] as? JsonPrimitive)?.booleanOrNull ?: continue
                result[id] = item.copy(inactive = inactive)
            }
        }
    }
    return result
}
