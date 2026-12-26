package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A source supplies candidate IDs once. It never becomes a membership rule. */
sealed interface MemberSource {
    val name: String
    data class Subscribers(val channel: Channel) : MemberSource {
        override val name get() = "#${channel.name}"
    }
    data class Group(val id: Long, override val name: String) : MemberSource
}

internal suspend fun ChatClient.sourceIds(source: MemberSource, directory: GroupDirectory? = null): Set<Long> = when (source) {
    is MemberSource.Subscribers -> {
        val channel = source.channel
        if (channelInfo(channel.id).channel != channel) throw ChatFailure(Problem.DirectoryChanged)
        subscriberIds(channel.id)
    }
    is MemberSource.Group -> {
        val data = directory ?: GroupDirectory(groups().associateBy { it.id }, emptyList())
        val group = data.groups[source.id]
        if (group == null || group.system || group.inactive || group.name != source.name) throw ChatFailure(Problem.DirectoryChanged)
        val pending = ArrayDeque(listOf(group.id))
        val visited = mutableSetOf<Long>()
        buildSet {
            while (pending.isNotEmpty()) {
                val id = pending.removeFirst()
                if (!visited.add(id)) continue
                val child = data.groups[id]?.takeUnless { it.inactive } ?: continue
                addAll(child.members)
                pending.addAll(child.subgroups)
            }
        }
    }
}

data class MemberPickerState(
    val sources: List<MemberSource> = emptyList(), val source: MemberSource? = null, val groups: Boolean = false,
    val people: List<Person> = emptyList(), val loading: Boolean = false, val problem: Problem? = null,
) {
    fun matching(query: String, subscribers: SubscriberDirectory? = null): List<Person> {
        val term = query.trim()
        if (term.isEmpty()) return people
        val id = term.removePrefix("#").toLongOrNull()
        return people.filter { it.id == id || it.name.contains(term, true) || subscribers?.matches(it.id, term) == true }
    }
}

class MemberPicker internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                        private val muted: () -> Set<Long>) {
    private val mutable = MutableStateFlow<MemberPickerState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var candidates = emptyList<Person>()
    private var exclude: Long? = null
    private var directory: GroupDirectory? = null

    internal fun open(people: List<Person>, groups: Boolean = false, exclude: Long? = null) {
        if (mutable.value != null) return
        this.exclude = exclude
        candidates = people
        load(MemberPickerState(groups = groups))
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
                if (source == null && panel.groups) {
                    val rows = client.groups()
                    ensureActive()
                    val data = GroupDirectory(rows.associateBy { it.id }, emptyList())
                    directory = data
                    panel.copy(sources = data.browser.activeGroups().map { MemberSource.Group(it.id, it.name) })
                } else if (source == null) {
                    val channels = client.discover().filterNot { it.channel.id == exclude }.map { MemberSource.Subscribers(it.channel) }
                    panel.copy(sources = channels.sortedBy { it.name.lowercase() })
                } else {
                    val ids = client.sourceIds(source, directory)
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
        if (panel.source == null) close() else mutable.value = MemberPickerState(panel.sources, groups = panel.groups)
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
        directory = null
        candidates = emptyList()
    }
}
