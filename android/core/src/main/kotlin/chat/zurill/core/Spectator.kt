package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A visitor has no account, event queue, write operations or workspace storage. */
interface SpectatorClient {
    val origin: String
    suspend fun channels(): List<Channel>
    suspend fun topics(channel: Channel): List<Topic>
    suspend fun messages(thread: Conversation.Thread, before: Long?): Page
}

data class SpectatorState(
    val channel: Channel? = null,
    val topic: String? = null,
    val channels: List<Channel> = emptyList(),
    val topics: List<Topic> = emptyList(),
    val page: Page? = null,
    val loading: Boolean = false,
    val problem: Problem? = null,
)

class SpectatorStore(private val client: SpectatorClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(SpectatorState())
    val state = mutable.asStateFlow()
    private var request: Job? = null

    fun clear() {
        request?.cancel()
        mutable.value = SpectatorState()
    }

    fun refresh() = load(state.value.channel, state.value.topic)

    fun open(channel: Channel) {
        if (channel in state.value.channels) load(channel)
    }

    fun open(topic: Topic) {
        val current = state.value
        if (current.channel != null && topic in current.topics) load(current.channel, topic.name)
    }

    fun older() {
        val current = state.value
        val page = current.page ?: return
        if (!current.loading && !page.oldest && page.messages.isNotEmpty()) load(current.channel, current.topic, page)
    }

    fun back(exit: () -> Unit) {
        val current = state.value
        when {
            current.topic != null -> load(current.channel)
            current.channel != null -> load(null)
            else -> { clear(); exit() }
        }
    }

    private fun load(channel: Channel?, topic: String? = null, previous: Page? = null) {
        request?.cancel()
        val target = SpectatorState(channel, topic, page = previous, loading = true)
        mutable.value = target
        request = scope.launch {
            val next = try {
                // Recheck the selection on every navigation, including Back and older pages.
                val channels = client.channels()
                ensureActive()
                when {
                    channel == null -> target.copy(channels = channels.sortedBy { it.name.lowercase() })
                    channel.private || channel !in channels -> throw ChatFailure(Problem.Forbidden)
                    topic == null -> target.copy(topics = client.topics(channel).sortedByDescending { it.lastMessageId })
                    else -> {
                        val thread = Conversation.Thread(channel, topic)
                        val before = previous?.messages?.first()?.id
                        val page = client.messages(thread, before)
                        var last = 0L
                        for (row in page.messages) {
                            val actual = row.conversation as? Conversation.Thread
                            if (actual == null || actual.channel != channel || actual.key != thread.key || row.id <= last ||
                                before != null && row.id >= before) throw ChatFailure(Problem.Server)
                            last = row.id
                        }
                        if (!page.oldest && page.messages.isEmpty()) throw ChatFailure(Problem.Server)
                        target.copy(page = page.copy(messages = page.messages + previous?.messages.orEmpty()))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // No stale channel names, topics or previous pages survive an access failure.
                SpectatorState(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
            ensureActive()
            mutable.value = next.copy(loading = false)
        }
    }
}
