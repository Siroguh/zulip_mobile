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
