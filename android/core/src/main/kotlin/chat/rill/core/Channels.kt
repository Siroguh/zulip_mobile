package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ChannelInfo(
    val channel: Channel,
    val description: String = "",
    val webPublic: Boolean = false,
    val sharedHistory: Boolean = true,
    val topics: TopicPolicy = TopicPolicy.Inherit,
    val folder: Long? = null,
)

data class NewChannel(
    val name: String = "",
    val description: String = "",
    val private: Boolean = false,
    val sharedHistory: Boolean = false,
    val announce: Boolean = false,
    val folder: Long? = null,
)

interface ChannelClient {
    suspend fun subscriptions(): List<Subscription>
    suspend fun channels(): List<Channel> = subscriptions().map { it.channel }
    suspend fun updateOptions(original: Subscription, options: ChannelOptions)
    suspend fun discover(): List<ChannelInfo>
    suspend fun defaultChannels(): List<DefaultChannel>
    suspend fun setDefaultChannel(id: Long, selected: Boolean)
    suspend fun channelInfo(id: Long): ChannelInfo
    suspend fun subscribers(id: Long): List<Person>
    suspend fun subscribe(channel: Channel, join: Boolean, user: Person? = null)
    suspend fun createChannel(input: NewChannel): Channel
    suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo)
    suspend fun channelEmail(id: Long): String
    suspend fun archivedChannels(): List<ChannelInfo>
    suspend fun archive(id: Long, archived: Boolean)
}

sealed interface ChannelPanel {
    data class Loading(val channel: Channel, val joined: Boolean, val options: Boolean = false) : ChannelPanel
    data class Browse(val available: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Create(val input: NewChannel = NewChannel()) : ChannelPanel
    data class Details(val info: ChannelInfo, val joined: Boolean) : ChannelPanel
    data class Edit(val original: ChannelInfo, val input: ChannelInfo = original) : ChannelPanel {
        val trimmed get() = input.copy(channel = input.channel.copy(name = input.channel.name.trim()))
        val valid get() = input.channel.name.isNotBlank() && original != trimmed
    }
    data class Email(val details: Details, val address: String) : ChannelPanel
    data class Archived(val items: List<ChannelInfo> = emptyList()) : ChannelPanel
    data class Members(val details: Details, val people: List<Person>, val adding: Boolean) : ChannelPanel
    data class Options(val original: Subscription, val input: ChannelOptions = original.options) : ChannelPanel {
        val valid get() = input != original.options && (input.color == original.options.color || input.validColor)
    }
}

data class ChannelState(val panel: ChannelPanel, val busy: Boolean = false, val problem: Problem? = null)

class Channels(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val optionsChanged: (Subscription) -> Unit,
    private val channelChanged: (ChannelInfo?) -> Unit,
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
            is ChannelPanel.Edit -> mutable.value = ChannelState(ChannelPanel.Details(panel.original, true))
            is ChannelPanel.Email -> mutable.value = ChannelState(panel.details)
            is ChannelPanel.Archived -> browse()
            is ChannelPanel.Details -> if (!panel.joined) browse()
            is ChannelPanel.Loading -> if (!panel.joined) browse()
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
        mutable.value = ChannelState(ChannelPanel.Loading(channel, joined))
        run { ChannelPanel.Details(client.channelInfo(channel.id), joined) }
    }

    fun edit(input: NewChannel) {
        if (mutable.value?.busy != true) mutable.value = ChannelState(ChannelPanel.Create(input))
    }

    fun editChannel(input: ChannelInfo) {
        val panel = mutable.value?.takeUnless { it.busy }?.panel ?: return
        val original = when (panel) {
            is ChannelPanel.Details -> panel.info.takeIf { panel.joined }
            is ChannelPanel.Edit -> panel.original
            else -> null
        } ?: return
        if (input.channel.id == original.channel.id) mutable.value = ChannelState(ChannelPanel.Edit(original, input))
    }

    fun saveChannel() {
        val panel = mutable.value?.panel as? ChannelPanel.Edit ?: return
        if (!panel.valid) return
        run(write = true) {
            client.editChannel(panel.original, panel.trimmed)
            currentCoroutineContext().ensureActive()
            channelChanged(panel.trimmed)
            null
        }
    }

    fun email() {
        val details = mutable.value?.panel as? ChannelPanel.Details ?: return
        run { ChannelPanel.Email(details, client.channelEmail(details.info.channel.id)) }
    }

    fun archived() {
        close()
        mutable.value = ChannelState(ChannelPanel.Archived())
        run { ChannelPanel.Archived(client.archivedChannels().sortedBy { it.channel.name.lowercase() }) }
    }

    fun archive(channel: Channel) {
        val panel = mutable.value?.panel
        val restoring = panel is ChannelPanel.Archived && panel.items.any { it.channel == channel }
        if (!restoring && (panel !is ChannelPanel.Details || !panel.joined || panel.info.channel != channel)) return
        run(write = true) {
            client.archive(channel.id, !restoring)
            currentCoroutineContext().ensureActive()
            channelChanged(null)
            null
        }
    }

    fun options(channel: Channel) {
        close()
        mutable.value = ChannelState(ChannelPanel.Loading(channel, joined = true, options = true))
        run {
            val subscription = client.subscriptions().singleOrNull { it.channel.id == channel.id }
                ?: throw ChatFailure(Problem.Forbidden)
            ChannelPanel.Options(subscription)
        }
    }

    fun editOptions(input: ChannelOptions) {
        val state = mutable.value?.takeUnless { it.busy } ?: return
        val panel = state.panel as? ChannelPanel.Options ?: return
        mutable.value = ChannelState(panel.copy(input = input))
    }

    fun saveOptions() {
        val panel = mutable.value?.panel as? ChannelPanel.Options ?: return
        if (!panel.valid) return
        run(write = true) {
            client.updateOptions(panel.original, panel.input)
            currentCoroutineContext().ensureActive()
            optionsChanged(panel.original.copy(options = panel.input))
            null
        }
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
