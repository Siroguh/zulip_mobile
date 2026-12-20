package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import java.security.MessageDigest

@Serializable private data class Single(val message: Raw)
@Serializable private data class Raw(val id: Long, val content: String, @SerialName("content_type") val type: String)
@Serializable private data class EditHistory(@SerialName("message_history") val history: List<Snapshot>)
@Serializable private data class Snapshot(
    @SerialName("user_id") val author: Long?,
    val timestamp: Long,
    val topic: String,
    val content: String? = null,
    @SerialName("prev_stream") val previousChannel: Long? = null,
    val stream: Long? = null,
)
@Serializable private data class Receipts(@SerialName("user_ids") val ids: List<Long>)
@Serializable private data class FlagResult(
    @SerialName("ignored_because_not_subscribed_channels") val skipped: List<Long> = emptyList(),
)

internal suspend fun Api.flags(ids: List<Long>, flag: String, add: Boolean) {
    if (ids.isEmpty()) return
    val result = form<FlagResult>("POST", "messages/flags", mapOf(
        "op" to if (add) "add" else "remove", "flag" to flag, "messages" to json.encodeToString(ids),
    ))
    if (result.skipped.isNotEmpty()) throw ChatFailure(Problem.Unsubscribed)
}

internal class MessageApi(private val api: Api) : MessageClient {
    override suspend fun report(id: Long, reason: String, description: String) {
        api.post("messages/$id/report", buildMap {
            put("report_type", reason)
            if (description.isNotBlank()) put("description", description)
        })
    }

    override suspend fun source(id: Long): String {
        val raw = api.get<Single>("messages/$id", mapOf("apply_markdown" to "false")).message
        if (raw.id != id || raw.type != "text/x-markdown") throw ChatFailure(Problem.Server)
        return raw.content
    }

    override suspend fun revisions(id: Long) = api.get<EditHistory>("messages/$id/history", mapOf("allow_empty_topic_name" to "true")).history.map {
        Revision(it.author, it.timestamp, it.topic, it.content, it.previousChannel, it.stream)
    }

    override suspend fun readers(id: Long): List<Person> {
        val ids = api.get<Receipts>("messages/$id/read_receipts").ids
        if (ids.isEmpty()) return emptyList()
        val names = api.get<Members>("users").members.associateBy { it.id }
        return ids.map { names[it]?.person() ?: Person(it, "#$it") }
    }

    override suspend fun change(id: Long, change: MessageChange) {
        val path = "messages/$id"
        when (change) {
            MessageChange.Unread -> api.flags(listOf(id), "read", false)
            is MessageChange.Star -> api.flags(listOf(id), "starred", change.enabled)
            is MessageChange.Collapse -> api.flags(listOf(id), "collapsed", change.enabled)
            is MessageChange.HidePreviews -> api.flags(listOf(id), "hide_link_previews", change.enabled)
            is MessageChange.Interact -> api.post("submessage", mapOf("message_id" to id.toString(),
                "msg_type" to "widget", "content" to change.action.content().toString()))
            is MessageChange.React -> {
                val fields = buildMap {
                    put("emoji_name", change.emoji.name)
                    if (change.emoji.code.isNotEmpty()) {
                        put("emoji_code", change.emoji.code)
                        put("reaction_type", change.emoji.type)
                    }
                }
                api.form<JsonObject>(if (change.add) "POST" else "DELETE", "$path/reactions", fields)
            }
            is MessageChange.Edit -> {
                if (change.replacement.messageLength() !in 1..api.messageLimit) throw ChatFailure(Problem.Rejected)
                api.form<JsonObject>("PATCH", path, mapOf(
                    "content" to change.replacement,
                    "prev_content_sha256" to MessageDigest.getInstance("SHA-256").digest(change.original.toByteArray()).toHexString(),
                ))
            }
            MessageChange.Delete -> api.form<JsonObject>("DELETE", path, emptyMap())
        }
    }
}
