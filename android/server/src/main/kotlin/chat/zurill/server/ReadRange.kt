package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable private data class FlagBatch(
    @SerialName("last_processed_id") val last: Long?,
    @SerialName("found_newest") val newest: Boolean,
    @SerialName("ignored_because_not_subscribed_channels") val skipped: List<Long> = emptyList(),
)

internal suspend fun Api.markRange(feed: Feed, me: Person, read: Boolean, start: Long?) {
    if (featureLevel < 155 || feed is Feed.Results && !feed.query.canMarkRange) throw ChatFailure(Problem.Forbidden)
    val narrow = feed.narrow(me, featureLevel)
    if (narrow.isEmpty() && (feed != Feed.Recent || !read)) throw ChatFailure(Problem.Forbidden)
    updateRange(narrow.toString(), "read", read, start)
}

/** Walk backwards from the selected notification. Later arrivals are outside every
 * batch, even when Zulip reduces the batch size or the client loses a response. */
internal suspend fun Api.markThrough(chat: Conversation, me: Person, through: Long, authorize: suspend () -> Unit) {
    val narrow = buildJsonArray {
        Feed.Chat(chat).narrow(me, featureLevel).forEach { add(it) }
        add(buildJsonObject { put("operator", "is"); put("operand", "unread") })
    }
    var cursor = through
    var include = true
    while (true) {
        authorize()
        val batch = post("messages/flags/narrow", mapOf("anchor" to cursor.toString(), "include_anchor" to include.toString(),
            "num_before" to "1000", "num_after" to "0", "narrow" to narrow.toString(), "op" to "add", "flag" to "read"))
        batch.requireApplied()
        val oldest = (batch["found_oldest"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw ChatFailure(Problem.Server)
        fun id(field: String) = (batch[field] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
        val first = id("first_processed_id")
        val last = id("last_processed_id")
        if (oldest && !include && batch["first_processed_id"] == JsonNull && batch["last_processed_id"] == JsonNull) return
        if (first == null || last == null || first !in 1L..last || (if (include) last != cursor else last >= cursor))
            throw ChatFailure(Problem.Server)
        if (oldest) return
        cursor = first
        include = false
    }
}

internal suspend fun Api.unstar(scope: StarScope, me: Person) {
    if (featureLevel < 155) throw ChatFailure(Problem.Forbidden)
    updateRange(scope.feed.narrow(me, featureLevel).toString(), "starred", false, null)
}

private suspend fun Api.updateRange(narrow: String, flag: String, add: Boolean, start: Long?) {
    var cursor = start
    var include = true
    var partial = false
    while (true) {
        val result = form<FlagBatch>("POST", "messages/flags/narrow", mapOf(
            "anchor" to (cursor?.toString() ?: "oldest"), "include_anchor" to include.toString(),
            "num_before" to "0", "num_after" to "1000", "narrow" to narrow,
            "op" to if (add) "add" else "remove", "flag" to flag,
        ))
        if (result.skipped.isNotEmpty()) partial = true
        if (result.newest) break
        if (result.last == null) throw ChatFailure(Problem.Server)
        if (!include && result.last <= requireNotNull(cursor)) throw ChatFailure(Problem.Server)
        cursor = result.last
        include = false
    }
    if (partial) throw ChatFailure(Problem.Unsubscribed)
}
