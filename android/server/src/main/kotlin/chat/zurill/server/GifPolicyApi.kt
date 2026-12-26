package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

internal fun gifField(level: Int) = if (level >= 453) "gif_rating_policy" else "giphy_rating"

internal fun JsonObject.gifPolicy(level: Int): GifPolicy? {
    val options = when {
        level >= 453 -> "gif_rating_policy_options"
        level >= 442 -> "gif_rating_options"
        level >= 55 -> "giphy_rating_options"
        else -> return null
    }
    return gifPolicy(this["realm_${gifField(level)}"], this[options])
}

internal fun gifPolicy(value: JsonElement?, options: JsonElement?): GifPolicy? {
    fun number(item: JsonElement?) = (item as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
    val selected = number(value) ?: return null
    val choices = options as? JsonObject ?: return null
    val ids = mutableMapOf<GifRating, Int>()
    val seen = mutableSetOf<Int>()
    for ((name, item) in choices) {
        val id = number((item as? JsonObject)?.get("id")) ?: return null
        if (!seen.add(id)) return null
        GifRating.entries.find { it.key == name }?.let { ids[it] = id }
    }
    if (GifRating.Disabled !in ids || ids.size < 2) return null
    return GifPolicy(ids.entries.singleOrNull { it.value == selected }?.key ?: return null, ids)
}
