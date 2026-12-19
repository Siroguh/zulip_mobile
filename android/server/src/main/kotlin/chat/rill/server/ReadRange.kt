package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable private data class FlagBatch(
    @SerialName("last_processed_id") val last: Long?,
    @SerialName("found_newest") val newest: Boolean,
    @SerialName("ignored_because_not_subscribed_channels") val skipped: List<Long> = emptyList(),
)

internal suspend fun Api.markRange(feed: Feed, me: Person, read: Boolean, start: Long?) {
    val narrow = feed.narrow(me, featureLevel)
    if (narrow.isEmpty() && (feed != Feed.Recent || !read)) throw ChatFailure(Problem.Forbidden)
    var cursor = start
    var include = true
    var partial = false
    while (true) {
        val result = form<FlagBatch>("POST", "messages/flags/narrow", mapOf(
            "anchor" to (cursor?.toString() ?: "oldest"), "include_anchor" to include.toString(),
            "num_before" to "0", "num_after" to "1000", "narrow" to narrow.toString(),
            "op" to if (read) "add" else "remove", "flag" to "read",
        ))
        if (result.skipped.isNotEmpty()) partial = true
        if (result.newest || result.last == null) break
        if (!include && result.last <= requireNotNull(cursor)) throw ChatFailure(Problem.Server)
        cursor = result.last
        include = false
    }
    if (partial) throw ChatFailure(Problem.Unsubscribed)
}
