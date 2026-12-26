package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** A separate, immutable public view of the synthetic messages, even after using the demo account. */
class DemoSpectator(private val load: (String) -> String) : SpectatorClient {
    override val origin = "https://demo.example.org"

    override suspend fun channels() = withContext(Dispatchers.IO) {
        val data = json.parseToJsonElement(load("spectator.json")).jsonObject
        spectatorChannels(data.getValue("register").jsonObject, 480)
    }

    private suspend fun history(channel: Channel) = withContext(Dispatchers.IO) {
        if (channel !in channels()) throw ChatFailure(Problem.Forbidden)
        json.decodeFromString<Messages>(load("messages.json")).messages.filter {
            it.type == "stream" && it.streamId == channel.id && it.recipient == JsonPrimitive(channel.name)
        }
    }

    override suspend fun topics(channel: Channel) = history(channel).asReversed().distinctBy { it.subject.lowercase() }
        .map { Topic(it.subject, it.id) }

    override suspend fun messages(thread: Conversation.Thread, before: Long?): Page {
        val rows = history(thread.channel).filter { it.subject == thread.topic && (before == null || it.id < before) }
        return Messages(rows.takeLast(2), oldest = rows.size <= 2).page(Person(0, ""))
    }
}
