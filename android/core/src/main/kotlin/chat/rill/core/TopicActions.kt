package chat.rill.core

enum class MoveRange { One, FromHere, EntireTopic }

enum class TopicVisibility { Default, Muted, Unmuted, Followed }

fun topicKey(channelId: Long, name: String) = "channel:$channelId:${name.lowercase()}"

data class Move(
    val messageId: Long,
    val from: Conversation.Thread,
    val to: Conversation.Thread,
    val range: MoveRange,
    val notifyOld: Boolean = false,
    val notifyNew: Boolean = true,
)

interface TopicClient {
    suspend fun visibility(thread: Conversation.Thread, value: TopicVisibility)
    suspend fun move(move: Move)
    suspend fun deleteTopic(thread: Conversation.Thread)
}

data class MoveEditor(val move: Move, val channels: List<Channel> = emptyList())

val Conversation.Thread.resolved get() = topic.startsWith("✔ ")
fun Conversation.Thread.toggleResolved() = copy(topic = if (resolved) topic.removePrefix("✔ ") else "✔ $topic")
