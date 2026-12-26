package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Zulip omits the current user from this list, including in a self-DM. */
data class DirectEntry(val latest: Long, val others: Set<Long>)

class DirectIndex internal constructor(entries: List<DirectEntry> = emptyList()) {
    private val newest = entries.sortedByDescending { it.latest }.distinctBy { it.others }.take(1000)
    internal val ids by lazy { newest.flatMapTo(mutableSetOf()) { it.others } }
    val available get() = newest.isNotEmpty()

    fun latest(chat: Conversation.Direct, me: Long): Long? {
        val others = chat.people.mapTo(mutableSetOf()) { it.id } - me
        return newest.find { it.others == others }?.latest
    }

    internal fun without(ids: Set<Long>): DirectIndex =
        if (newest.none { it.latest in ids }) this else DirectIndex(newest.filterNot { it.latest in ids })

    internal fun received(messages: List<MessageUpdate.New>, me: Long): DirectIndex {
        val added = messages.mapNotNull { item ->
            val chat = item.message.conversation as? Conversation.Direct ?: return@mapNotNull null
            DirectEntry(item.message.id, chat.people.mapTo(mutableSetOf()) { it.id } - me)
        }
        return if (added.isEmpty()) this else DirectIndex(added + newest)
    }

    fun resolve(me: Person, people: Map<Long, Person>, muted: Set<Long>, groupsOnly: Boolean = false): List<Conversation.Direct> =
        newest.mapNotNull { entry ->
            if (groupsOnly && entry.others.size < 2 || entry.others.any { it in muted }) return@mapNotNull null
            // Never silently reduce a group to just its active or known members.
            val recipients = entry.others.map { people[it] ?: return@mapNotNull null }
            Conversation.Direct.of(recipients.ifEmpty { listOf(me) }, me)
        }
}

fun List<Conversation.Direct>.matchingDirects(text: String, selected: Set<Long> = emptySet()): List<Conversation.Direct> {
    val words = text.replace(',', ' ').suggestionWords().filter { it.isNotBlank() }
    if (words.isEmpty() && selected.isEmpty()) return this
    return filter { chat ->
        selected.all { id -> chat.people.any { it.id == id } } && words.all { word ->
            chat.people.any { it.name.contains(word, ignoreCase = true) || it.id.toString() == word.removePrefix("#") }
        }
    }
}

data class DirectBrowser(val initial: String, val names: Map<Long, Person> = emptyMap(), val loading: Boolean = true,
                         val problem: Problem? = null)

/** Only resolve names when the browser is opened. No history pages or message bodies are fetched. */
class DirectConversations internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                              private val cache: WorkspaceCache, private val workspace: () -> Workspace,
                                              private val lookup: suspend (Set<Long>) -> List<Person> = client::peopleById,
                                              private val open: (Conversation.Direct) -> Unit) {
    private val mutable = MutableStateFlow(DirectIndex())
    val index = mutable.asStateFlow()
    private val panel = MutableStateFlow<DirectBrowser?>(null)
    val state = panel.asStateFlow()
    private var request: Job? = null
    private var known = emptyMap<Long, Person>()
    private var unavailable = emptySet<Long>()

    internal fun invalidatePeople() {
        request?.cancel()
        known = emptyMap()
        unavailable = emptySet()
    }

    internal fun deleted(ids: Set<Long>) {
        val before = mutable.value
        mutable.value = before.without(ids)
        if (mutable.value !== before) state.value?.let { browse(it.initial) }
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Disconnected in changes || Change.AccessDenied in changes) {
            close()
            invalidatePeople()
            mutable.value = DirectIndex()
            return
        }
        val refresh = changes.affectDirectory()
        if (refresh) invalidatePeople()
        val before = mutable.value
        val base = if (Change.Registered in changes) DirectIndex(changes.filterIsInstance<Change.DirectHistory>()
            .singleOrNull()?.conversations.orEmpty()) else before
        val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items
        mutable.value = base.received(updates.orEmpty().filterIsInstance<MessageUpdate.New>(), client.me.id)
        if (refresh || mutable.value !== before) state.value?.let { browse(it.initial) }
    }

    internal fun names(source: DirectIndex): Map<Long, Person> {
        val names = known.toMutableMap()
        cache.directory.cached?.forEach { if (it.id in source.ids) names[it.id] = it }
        for (row in workspace().messages) (row.conversation as? Conversation.Direct)?.people?.forEach {
            if (it.id in source.ids) names.putIfAbsent(it.id, it)
        }
        return names
    }

    internal suspend fun complete(source: DirectIndex, names: Map<Long, Person>): Map<Long, Person> {
        val missing = source.ids - names.keys - unavailable
        if (missing.isEmpty()) return names
        val resolved = lookup(missing)
        currentCoroutineContext().ensureActive()
        if (index.value !== source) throw ChatFailure(Problem.DirectoryChanged)
        known = names + resolved.filter { it.id in missing }.associateBy { it.id }
        unavailable = (unavailable + missing - known.keys).intersect(source.ids)
        return known
    }

    fun browse(text: String = "") {
        val current = workspace()
        if (current.screen != Screen.Home(Tab.Direct) || !current.mutesLoaded || !index.value.available) return close()
        request?.cancel()
        val source = index.value
        val names = names(source)
        val loading = source.ids.any { it !in names && it !in unavailable }
        panel.value = DirectBrowser(text, names, loading = loading)
        if (!loading) return
        request = scope.launch {
            try {
                panel.value = DirectBrowser(text, complete(source, names), loading = false)
            } catch (e: ChatFailure) {
                ensureActive()
                panel.value = DirectBrowser(text, names, loading = false, problem = e.problem)
            }
        }
    }

    fun choose(chat: Conversation.Direct) {
        val current = workspace()
        val browser = state.value ?: return
        if (current.screen != Screen.Home(Tab.Direct) || !current.mutesLoaded) return
        val exact = index.value.resolve(client.me, browser.names, current.mutedUsers).find { it.people == chat.people } ?: return
        close()
        open(exact)
    }

    fun close() {
        request?.cancel()
        panel.value = null
    }
}
