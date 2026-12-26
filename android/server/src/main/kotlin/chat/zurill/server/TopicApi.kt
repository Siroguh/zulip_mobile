package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import java.util.concurrent.TimeUnit

@Serializable private data class Deletion(val complete: Boolean)

internal fun moveDeadline(error: JsonObject): MoveDeadline? {
    if (error.string("result") != "error" || error.string("code") != "MOVE_MESSAGES_TIME_LIMIT_EXCEEDED") return null
    fun positive(key: String) = (error[key] as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 }
    val first = positive("first_message_id_allowed_to_move")
    val allowed = positive("total_messages_allowed_to_move")
    val total = positive("total_messages_in_topic")
    return MoveDeadline(if (allowed != null && total != null && allowed < total) MoveWindow(first, allowed, total) else MoveWindow(first))
}

internal class TopicApi(private val api: Api) : TopicClient {
    private val summaryHttp by lazy {
        api.http.newBuilder().readTimeout(60, TimeUnit.SECONDS).callTimeout(65, TimeUnit.SECONDS).build()
    }

    override suspend fun summarize(thread: Conversation.Thread): MessageBody {
        if (api.featureLevel < 350 || thread.channel.id <= 0) throw ChatFailure(Problem.Forbidden)
        // The web client sends the channel ID as a string, even for an empty topic.
        val narrow = buildJsonArray {
            addJsonObject { put("operator", "channel"); put("operand", thread.channel.id.toString()) }
            addJsonObject { put("operator", "topic"); put("operand", thread.topic) }
        }
        val response = api.get<JsonObject>("messages/summary", mapOf("narrow" to narrow.toString()), summaryHttp)
        return withContext(Dispatchers.Default) { response.summaryBody() }
    }

    override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) {
        if (!value.supported(api.featureLevel) || thread.topic.isEmpty() && api.featureLevel < 334) throw ChatFailure(Problem.Forbidden)
        val code = when (value) {
            TopicVisibility.Default -> 0
            TopicVisibility.Muted -> 1
            TopicVisibility.Unmuted -> 2
            TopicVisibility.Followed -> 3
        }
        val target = mapOf("stream_id" to thread.channel.id.toString(), "topic" to thread.topic)
        val result = if (api.featureLevel >= 170) api.post("user_topics", target + ("visibility_policy" to code.toString()))
            else api.form<JsonObject>("PATCH", "users/me/subscriptions/muted_topics", target +
                ("op" to if (value == TopicVisibility.Muted) "add" else "remove"))
        if (result.string("result") != "success" || !result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
            throw ChatFailure(Problem.Server)
    }

    override suspend fun move(move: Move) {
        val fields = buildMap {
            if (move.from.channel.id != move.to.channel.id) put("stream_id", move.to.channel.id.toString())
            if (move.from.topic != move.to.topic) put("topic", move.to.topic)
            require(isNotEmpty())
            put("propagate_mode", when (move.range) {
                MoveRange.One -> "change_one"
                MoveRange.FromHere -> "change_later"
                MoveRange.EntireTopic -> "change_all"
            })
            put("send_notification_to_old_thread", move.notifyOld.toString())
            put("send_notification_to_new_thread", move.notifyNew.toString())
        }
        api.form<JsonObject>("PATCH", "messages/${move.messageId}", fields)
    }

    override suspend fun deleteTopic(thread: Conversation.Thread) {
        val path = "streams/${thread.channel.id}/delete_topic"
        val fields = mapOf("topic_name" to thread.topic)
        // A successful HTTP response may only have removed one batch.
        do {
            val result = api.form<Deletion>("POST", path, fields)
        } while (!result.complete)
    }
}

internal fun JsonObject.summaryBody(): MessageBody {
    if (string("result") != "success" || "ignored_parameters_unsupported" in this && this["ignored_parameters_unsupported"] != JsonArray(emptyList()))
        throw ChatFailure(Problem.Server)
    val html = (this["summary"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw ChatFailure(Problem.Server)
    if (html.isBlank() || html.length > 131_072) throw ChatFailure(Problem.Server)
    return MessageBody(html, hidePreviews = true, hideImages = true).takeIf { it.preview.isNotBlank() }
        ?: throw ChatFailure(Problem.Server)
}
