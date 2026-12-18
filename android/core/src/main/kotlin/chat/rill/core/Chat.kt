package chat.rill.core

data class Person(val id: Long, val name: String)
data class Channel(val id: Long, val name: String, val private: Boolean = false)
data class Topic(val name: String, val lastMessageId: Long)

sealed interface Conversation {
    val key: String
    val title: String

    data class Thread(val channel: Channel, val topic: String) : Conversation {
        override val title get() = topic
        override val key get() = "channel:${channel.id}:${topic.lowercase()}"
    }

    // Exclude the current user except for a conversation with oneself.
    class Direct private constructor(val people: List<Person>) : Conversation {
        override val title = people.joinToString { it.name }
        override val key = "dm:" + people.joinToString(",") { it.id.toString() }

        companion object {
            fun of(recipients: List<Person>, me: Person): Direct {
                require(recipients.isNotEmpty())
                val others = recipients.filterNot { it.id == me.id }.distinctBy { it.id }.sortedBy { it.id }
                return Direct(others.ifEmpty { listOf(me) })
            }
        }
    }
}

data class Message(
    val id: Long,
    val sender: Person,
    val conversation: Conversation,
    val timestamp: Long,
    val html: String,
    val unread: Boolean,
)

sealed interface Feed {
    data object Recent : Feed
    data object Directs : Feed
    data class Chat(val conversation: Conversation) : Feed
}

data class Page(val messages: List<Message>, val oldest: Boolean)

interface ChatClient {
    val me: Person
    val organization: String
    suspend fun channels(): List<Channel>
    suspend fun topics(channel: Channel): List<Topic>
    suspend fun people(): List<Person>
    suspend fun messages(feed: Feed, before: Long? = null): Page
    suspend fun send(to: Conversation, text: String): Long
    suspend fun markRead(ids: List<Long>)
}

enum class Problem { Address, Credentials, Forbidden, RateLimit, Network, Server, Storage, Send }
class ChatFailure(val problem: Problem) : Exception(problem.name)
