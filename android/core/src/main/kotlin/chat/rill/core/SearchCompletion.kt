package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed interface SearchSource {
    data object People : SearchSource
    data object Channels : SearchSource
    data class Topics(val channel: Channel?) : SearchSource
    data class Filters(val choices: List<SearchFilter>) : SearchSource
}

data class SearchOption(val label: String, val operand: String, val id: Long? = null, val filter: SearchFilter? = null)

data class SearchCompletion(val range: Selection, val source: SearchSource, val query: String,
                            val direct: Boolean, val selected: Set<Long>, val level: Int) {
    fun choose(option: SearchOption, another: Boolean = false): Selection {
        val suffix = when {
            direct && another && range.text.getOrNull(range.end) != ',' -> ","
            range.end == range.text.length -> " "
            else -> ""
        }
        return range.insert(option.operand + suffix)
    }

    fun options(state: Workspace, data: SearchData, emptyTopic: String, me: Long): List<SearchOption> {
        val words = query.trim().split(Regex("\\s+"))
        fun matches(label: String, id: Long? = null) = (id != null && id.toString() == query) || words.all { label.contains(it, true) }
        val options = when (source) {
            is SearchSource.Filters -> source.choices.filter { matches(it.operand) }.map {
                SearchOption(it.syntax, it.operand, filter = it)
            }
            SearchSource.Channels -> state.channels.filter { matches(it.name, it.id) }.map {
                val value = if (it.name.toLongOrNull() != null) it.id.toString() else it.name.searchOperand()
                SearchOption("#${it.name}", value, it.id)
            }
            SearchSource.People -> {
                if (!state.mutesLoaded || data.source != source) return emptyList()
                // Preserve prefix priority without sorting the whole organization on every keystroke.
                val prefix = mutableListOf<Person>()
                val other = mutableListOf<Person>()
                for (person in data.people) {
                    if (person.id in state.mutedUsers || person.id in selected || selected.isNotEmpty() && person.id == me) continue
                    if (person.name.removePrefix("#").startsWith(query, true)) {
                        prefix += person
                        if (prefix.size == 50) break
                    } else if (other.size < 50 && (matches(person.name, person.id) || person.id == me && query.equals("me", true))) other += person
                }
                return (prefix + other.take(50 - prefix.size)).map { SearchOption(it.name, if (it.id == me) "me" else it.id.toString(), it.id) }
            }
            is SearchSource.Topics -> {
                val names = if (source.channel == null) state.messages.asReversed().mapNotNull {
                    (it.conversation as? Conversation.Thread)?.topic
                } else if (data.source == source) data.topics.map { it.name } else return emptyList()
                names.distinctBy { it.lowercase() }.mapNotNull { name ->
                    if (name.isEmpty() && level < 334) return@mapNotNull null
                    val label = name.ifEmpty { emptyTopic }
                    if (matches(label)) SearchOption(label, name.searchOperand()) else null
                }
            }
        }
        return options.sortedBy { !it.label.removePrefix("#").startsWith(query, true) }.take(50)
    }
}

/** Use the same token boundaries as Search, including inside an unfinished quoted operand.
 * Replace only the operand under the cursor, never a later filter or another DM participant. */
fun Selection.searchCompletion(channels: List<Channel>, level: Int): SearchCompletion? {
    if (start != end) return null
    val tokens = searchToken.findAll(text).takeWhile { it.range.first <= start }.toList()
    val current = tokens.lastOrNull()?.takeIf { start <= it.range.last + 1 } ?: return null
    // Let a typed name span words until a new operator. A chosen person is always an ID.
    val match = if (':' in current.value) current else tokens.lastOrNull { ':' in it.value } ?: return null
    val prefix = match.value.substringBefore(':')
    val operator = prefix.removePrefix("-").searchOperator()
    val from = match.range.first + prefix.length + 1
    if (start < from) return null
    val direct = operator == "dm"
    if (match != current && (operator !in setOf("sender", "mentions", "dm-including", "dm") ||
            match.value.substringAfterLast(':').substringAfterLast(',').let { it == "me" || it.toLongOrNull() != null || '@' in it })) return null
    val source = when (operator) {
        "channel" -> SearchSource.Channels
        "topic" -> {
            val filter = Search(text).terms.singleOrNull { it.operator == "channel" && !it.negated }?.operand
            val channel = if (filter == null) null else channels.singleOrNull {
                if (filter.toLongOrNull() != null) it.id.toString() == filter else it.name.equals(filter, true)
            } ?: return null
            SearchSource.Topics(channel)
        }
        "dm", "sender" -> SearchSource.People
        "dm-including" -> if (level >= 177) SearchSource.People else return null
        "mentions" -> if (level >= 446) SearchSource.People else return null
        else -> SearchSource.Filters(SearchFilter.choices(operator)?.filter {
            level >= it.since && !(prefix.startsWith('-') && it == SearchFilter.All)
        } ?: return null)
    }
    var left = from
    var right = current.range.last + 1
    val selected = mutableSetOf<Long>()
    if (direct) {
        left = text.lastIndexOf(',', start - 1).plus(1).coerceAtLeast(from)
        right = text.indexOf(',', start).takeIf { it in start until right } ?: right
        val others = text.substring(from, left) + text.substring(right, current.range.last + 1)
        for (person in others.split(',')) if (person.isNotEmpty()) selected.add(person.toLongOrNull() ?: return null)
    }
    val query = text.substring(left, start).trim('"').decodeSearchOperand()
    return SearchCompletion(Selection(text, left, right), source, query, direct, selected, level)
}

data class SearchData(val source: SearchSource? = null, val people: List<Person> = emptyList(),
                      val topics: List<Topic> = emptyList(), val loading: Boolean = false, val problem: Problem? = null)

/** Request one directory per active operand, not once per keystroke. Never send partial queries. */
class SearchSuggestions internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                             private val cache: WorkspaceCache = WorkspaceCache()) {
    private val mutable = MutableStateFlow(SearchData())
    val state = mutable.asStateFlow()
    private var request: Job? = null

    fun show(source: SearchSource?) {
        if (source == mutable.value.source) return
        load(source)
    }

    internal fun apply(changes: Set<Change>) {
        val source = mutable.value.source ?: return
        when {
            Change.AccessDenied in changes || Change.Disconnected in changes -> {
                request?.cancel()
                mutable.value = SearchData(source, problem = if (Change.AccessDenied in changes) Problem.Forbidden else Problem.Network)
            }
            Change.Registered in changes || source == SearchSource.People && changes.affectDirectory() -> load(source)
            source is SearchSource.Topics && source.channel != null -> {
                if (Change.Channels in changes || Change.AccountChanged in changes || changes.any {
                        it is Change.Subscriptions || it is Change.TopicMoves || it is Change.Retention
                    } ||
                    (Change.History in changes || Change.NewMessage in changes) && changes.none { it is Change.MessageUpdates }) load(source)
            }
        }
    }

    internal fun receiveTopics(activity: Map<Long, TopicActivity>) {
        val data = mutable.value
        val channel = (data.source as? SearchSource.Topics)?.channel ?: return
        val updates = activity[channel.id] ?: return
        if (!data.loading && data.problem == null) {
            mutable.value = data.copy(topics = cache.cachedTopics(channel) ?: updates.merge(data.topics))
        }
    }

    fun retry() = load(mutable.value.source)

    private fun load(source: SearchSource?) {
        request?.cancel()
        if (source == SearchSource.People) cache.directory.cached?.let {
            mutable.value = SearchData(source, people = it)
            return
        }
        val channel = (source as? SearchSource.Topics)?.channel
        if (channel != null) cache.cachedTopics(channel)?.let {
            mutable.value = SearchData(source, topics = it)
            return
        }
        val remote = source == SearchSource.People || channel != null
        mutable.value = SearchData(source, loading = remote)
        if (!remote) return
        request = scope.launch {
            delay(120)
            try {
                val data = if (channel != null) SearchData(source, topics = cache.lookupTopics(channel, client))
                    else SearchData(source, people = cache.directory.load(client))
                ensureActive()
                mutable.value = data
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = SearchData(source, problem = e.problem)
            }
        }
    }
}
