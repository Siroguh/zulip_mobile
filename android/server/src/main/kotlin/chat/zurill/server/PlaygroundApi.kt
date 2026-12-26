package chat.zurill.server

import chat.zurill.core.Playground
import kotlinx.serialization.json.*

/** Distinguish an authoritative empty list from missing or incompatible data. */
internal fun JsonElement?.playgroundList(): List<Playground>? {
    val seen = mutableSetOf<Long>()
    return (this as? JsonArray)?.map { row ->
        val item = row as? JsonObject ?: return null
        fun field(key: String) = (item[key] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        val id = item.number("id")?.takeIf { it > 0 && seen.add(it) } ?: return null
        Playground(id, field("name") ?: return null, field("pygments_language") ?: return null, field("url_template") ?: return null)
    }
}
