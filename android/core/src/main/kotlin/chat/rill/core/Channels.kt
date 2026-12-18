package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ChannelInfo(
    val channel: Channel,
    val description: String = "",
    val webPublic: Boolean = false,
    val sharedHistory: Boolean = true,
)

data class NewChannel(
    val name: String = "",
    val description: String = "",
    val private: Boolean = false,
    val sharedHistory: Boolean = false,
    val announce: Boolean = false,
)

interface ChannelClient {
    suspend fun channels(): List<Channel>
    suspend fun discover(): List<ChannelInfo>
    suspend fun channelInfo(id: Long): ChannelInfo
    suspend fun subscribers(id: Long): List<Person>
    suspend fun subscribe(channel: Channel, join: Boolean, user: Person? = null)
    suspend fun createChannel(input: NewChannel): Channel
}

sealed interface ChannelPanel {
    data class Browse(val available: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Create(val input: NewChannel = NewChannel()) : ChannelPanel
    data class Details(val info: ChannelInfo, val joined: Boolean) : ChannelPanel
    data class Members(val details: Details, val people: List<Person>, val adding: Boolean) : ChannelPanel
}

data class ChannelState(val panel: ChannelPanel, val busy: Boolean = false, val problem: Problem? = null)

class Channels(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val membershipChanged: (Channel?) -> Unit,
) {
    private val mutable = MutableStateFlow<ChannelState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var writing = false

    fun close() {
        request?.cancel()
        writing = false
        mutable.value = null
    }

    fun back() {
        if (writing) return
        val panel = mutable.value?.panel
        close()
        when (panel) {
            is ChannelPanel.Members -> mutable.value = ChannelState(panel.details)
            is ChannelPanel.Details -> if (!panel.joined) browse()
            else -> Unit
        }
    }

    fun browse() {
        close()
        mutable.value = ChannelState(ChannelPanel.Browse())
        run {
            val joined = client.channels().mapTo(mutableSetOf()) { it.id }
            ChannelPanel.Browse(client.discover().filterNot { it.channel.id in joined }.sortedBy { it.channel.name.lowercase() })
        }
    }

    fun details(channel: Channel, joined: Boolean) {
        close()
        mutable.value = ChannelState(ChannelPanel.Details(ChannelInfo(channel), joined))
        run { ChannelPanel.Details(client.channelInfo(channel.id), joined) }
    }

    fun edit(input: NewChannel) {
        if (mutable.value?.busy != true) mutable.value = ChannelState(ChannelPanel.Create(input))
    }

    fun create() {
        val input = (mutable.value?.panel as? ChannelPanel.Create)?.input ?: return
        if (input.name.isBlank()) return
        run(write = true) {
            val created = client.createChannel(input.copy(name = input.name.trim()))
            currentCoroutineContext().ensureActive()
            membershipChanged(created)
            null
        }
    }

    fun members(adding: Boolean = false) {
        val details = when (val panel = mutable.value?.panel) {
            is ChannelPanel.Details -> panel
            is ChannelPanel.Members -> panel.details
            else -> return
        }
        run {
            val members = client.subscribers(details.info.channel.id)
            val people = if (!adding) members else {
                val ids = members.mapTo(mutableSetOf()) { it.id }
                client.people().filterNot { it.id in ids || it.id == client.me.id }
            }
            ChannelPanel.Members(details, people.sortedBy { it.name.lowercase() }, adding)
        }
    }

    fun changeMembership(person: Person? = null) {
        val panel = mutable.value?.panel
        val details = when (panel) {
            is ChannelPanel.Details -> panel.takeIf { person == null }
            is ChannelPanel.Members -> panel.details.takeIf { person != null && person in panel.people && person.id != client.me.id }
            else -> null
        } ?: return
        val joining = if (panel is ChannelPanel.Members) panel.adding else !details.joined
        val channel = details.info.channel
        run(write = true) {
            client.subscribe(channel, joining, person)
            currentCoroutineContext().ensureActive()
            if (panel is ChannelPanel.Members) panel.copy(people = panel.people - requireNotNull(person))
            else {
                membershipChanged(channel.takeIf { joining })
                null
            }
        }
    }

    private fun run(write: Boolean = false, block: suspend () -> ChannelPanel?) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        writing = write
        mutable.value = state.copy(busy = true, problem = null)
        request = scope.launch {
            try {
                val next = block()
                ensureActive()
                mutable.value = next?.let { ChannelState(it) }
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            } finally {
                if (isActive) writing = false
            }
        }
    }
}
