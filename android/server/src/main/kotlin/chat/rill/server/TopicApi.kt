package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable private data class Deletion(val complete: Boolean)

internal class TopicApi(private val api: Api) : TopicClient {
    override suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility) {
        val code = when (value) {
            TopicVisibility.Default -> 0
            TopicVisibility.Muted -> 1
            TopicVisibility.Unmuted -> 2
            TopicVisibility.Followed -> 3
        }
        api.post("user_topics", mapOf("stream_id" to thread.channel.id.toString(), "topic" to thread.topic,
            "visibility_policy" to code.toString()))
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
