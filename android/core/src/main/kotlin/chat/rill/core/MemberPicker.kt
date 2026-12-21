package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A source supplies candidate IDs once. It never becomes a membership rule. */
sealed interface MemberSource {
    val name: String
    data class Subscribers(val channel: Channel) : MemberSource {
        override val name get() = "#${channel.name}"
    }
}

internal suspend fun ChatClient.sourceIds(source: MemberSource): Set<Long> = when (source) {
    is MemberSource.Subscribers -> {
        val channel = source.channel
        if (channelInfo(channel.id).channel != channel) throw ChatFailure(Problem.DirectoryChanged)
        subscriberIds(channel.id)
    }
}

data class MemberPickerState(
    val sources: List<MemberSource> = emptyList(), val source: MemberSource? = null,
    val people: List<Person> = emptyList(), val loading: Boolean = false, val problem: Problem? = null,
) {
    fun matching(query: String): List<Person> {
        val term = query.trim()
        if (term.isEmpty()) return people
        val id = term.removePrefix("#").toLongOrNull()
        return people.filter { it.id == id || it.name.contains(term, true) }
    }
}

class MemberPicker internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                        private val muted: () -> Set<Long>) {
    private val mutable = MutableStateFlow<MemberPickerState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var candidates = emptyList<Person>()

    internal fun open(people: List<Person>) {
        if (mutable.value != null) return
        candidates = people
        load(MemberPickerState())
    }

    fun choose(source: MemberSource) {
        val panel = mutable.value ?: return
        if (panel.loading || panel.source != null || source !in panel.sources) return
        load(panel.copy(source = source))
    }

    fun reload() {
        val panel = mutable.value ?: return
        if (!panel.loading) load(panel.copy(people = emptyList(), problem = null))
    }

    private fun load(panel: MemberPickerState) {
        request?.cancel()
        mutable.value = panel.copy(loading = true)
        request = scope.launch {
            val result = try {
                val source = panel.source
                if (source == null) {
                    val channels = client.discover().map { MemberSource.Subscribers(it.channel) }
                    panel.copy(sources = channels.sortedBy { it.name.lowercase() })
                } else {
                    val ids = client.sourceIds(source)
                    val hidden = muted()
                    val rows = candidates
                    fun eligible() = rows.filter { it.id in ids && it.id !in hidden }
                    panel.copy(people = if (rows.size < 512) eligible() else withContext(Dispatchers.Default) { eligible() })
                }
            } catch (e: ChatFailure) { panel.copy(problem = e.problem) }
            ensureActive()
            mutable.value = result
        }
    }

    internal fun selected(panel: MemberPickerState, ids: Set<Long>): List<Person>? {
        if (mutable.value !== panel || panel.source == null || panel.loading || panel.problem != null || ids.isEmpty()) return null
        val hidden = muted()
        return panel.people.filter { it.id in ids && it.id !in hidden }.takeIf { it.size == ids.size }
    }

    fun back() {
        val panel = mutable.value ?: return
        request?.cancel()
        if (panel.source == null) close() else mutable.value = MemberPickerState(panel.sources)
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
        candidates = emptyList()
    }
}
