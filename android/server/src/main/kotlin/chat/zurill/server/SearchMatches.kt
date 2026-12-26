package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

@Serializable
private data class MatchedMessage(
    @SerialName("match_content") val content: String,
    @SerialName("match_subject") val subject: String,
)

@Serializable
private data class MatchedMessages(
    val result: String,
    val messages: Map<String, MatchedMessage>,
    @SerialName("ignored_parameters_unsupported") val ignored: List<String> = emptyList(),
)

internal suspend fun Api.searchMatches(feed: Feed.Results, me: Person, ids: Set<Long>): Map<Long, SearchMatch> {
    require(ids.size in 1..75 && ids.all { it > 0 })
    val response = get<MatchedMessages>("messages/matches_narrow", mapOf(
        "msg_ids" to json.encodeToString(ids.sorted()), "narrow" to feed.narrow(me, featureLevel).toString(),
    ))
    if (response.result != "success" || response.ignored.isNotEmpty()) throw ChatFailure(Problem.Server)
    return buildMap {
        for ((key, match) in response.messages) {
            val id = key.toLongOrNull() ?: throw ChatFailure(Problem.Server)
            if (id !in ids || id.toString() != key) throw ChatFailure(Problem.Server)
            put(id, SearchMatch(match.content, match.subject))
        }
    }
}
