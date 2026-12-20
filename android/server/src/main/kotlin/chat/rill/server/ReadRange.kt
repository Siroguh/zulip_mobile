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
    if (featureLevel < 155 || feed is Feed.Results && !feed.query.canMarkRange) throw ChatFailure(Problem.Forbidden)
    val narrow = feed.narrow(me, featureLevel)
    if (narrow.isEmpty() && (feed != Feed.Recent || !read)) throw ChatFailure(Problem.Forbidden)
    updateRange(narrow.toString(), "read", read, start)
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
