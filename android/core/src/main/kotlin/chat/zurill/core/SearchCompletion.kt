package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

sealed interface SearchSource {
    data object People : SearchSource
    data object Channels : SearchSource
    data class Topics(val channel: Channel?) : SearchSource
    data class Filters(val choices: List<SearchFilter>, val excluded: Boolean = false) : SearchSource
}

data class SearchOption(val label: String, val operand: String, val id: Long? = null, val filter: SearchFilter? = null,
                        val group: Boolean = false) {
    fun term(operator: String, excluded: Boolean) = Term(operator,
        if (operator == "channel" || operator == "topic") operand.decodeSearchOperand() else operand, excluded)
}

private val whitespace = Regex("\\s+")
internal fun String.suggestionWords() = trim().split(whitespace)

/** Preserve source order within each group. Once the prefix group fills the list,
 * later matches cannot affect the result. */
internal inline fun <T> Sequence<T>.suggestions(prefix: (T) -> Boolean, matches: (T) -> Boolean): List<T> {
    val first = mutableListOf<T>()
    val other = mutableListOf<T>()
    for (row in this) {
        if (prefix(row)) {
            first += row
            if (first.size == 50) return first
        } else if (other.size < 50 && matches(row)) other += row
    }
    return first + other.take(50 - first.size)
}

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

    fun options(state: Workspace, data: SearchData, emptyTopic: String, me: Long,
                channels: List<Channel> = if (source == SearchSource.Channels) state.channels else emptyList(),
                conversations: List<Conversation.Direct> = emptyList()): List<SearchOption> {
        val words = query.suggestionWords()
        val numeric = query.toLongOrNull()?.takeIf { it.toString() == query }
        fun matches(label: String, id: Long? = null) = (id != null && id == numeric) || words.all { label.contains(it, true) }
        return when (source) {
            is SearchSource.Filters -> source.choices.filter { matches(it.operand) }.map {
                SearchOption(if (source.excluded) "-${it.syntax}" else it.syntax, it.operand, filter = it)
            }.sortedBy { !it.operand.startsWith(query, true) }.take(50)
            SearchSource.Channels -> channels.asSequence().suggestions({ it.name.startsWith(query, true) }, { matches(it.name, it.id) }).map {
                val value = if (it.name.toLongOrNull() != null) it.id.toString() else it.name.searchOperand()
                SearchOption("#${it.name}", value, it.id)
            }
            SearchSource.People -> {
                if (!state.mutesLoaded || data.source != source) return emptyList()
                val grouped = direct && (range.text.getOrNull(range.start - 1) == ',' || range.text.getOrNull(range.end) == ',')
                val people = data.people.asSequence().filterNot { it.id in state.mutedUsers || it.id in selected || grouped && it.id == me }
                    .suggestions({ it.name.removePrefix("#").startsWith(query, true) }, { matches(it.name, it.id) || it.id == me && query.equals("me", true) })
                    .map { SearchOption(it.name, if (it.id == me) "me" else it.id.toString(), it.id) }
                if (!direct || grouped || query.isBlank() || range.text.take(range.start).substringAfterLast(' ').removePrefix("-") != "dm:") return people
                val groups = conversations.matchingDirects(query).filter { chat ->
                    chat.people.size > 1 && chat.people.none { it.id in state.mutedUsers }
                }.take(5).map { chat -> SearchOption(chat.title, chat.people.joinToString(",") { it.id.toString() }, group = true) }
                (people.take(1) + groups + people.drop(1)).take(50)
            }
            is SearchSource.Topics -> {
                val names = if (source.channel == null) state.messages.asReversed().asSequence().mapNotNull {
                    (it.conversation as? Conversation.Thread)?.topic
                } else if (data.source == source) data.topics.asSequence().map { it.name } else return emptyList()
                fun label(name: String) = name.ifEmpty { emptyTopic }
                names.filter { it.isNotEmpty() || level >= 334 }.distinctBy { it.lowercase() }
                    .suggestions({ label(it).removePrefix("#").startsWith(query, true) }, { matches(label(it)) })
                    .map { SearchOption(label(it), it.searchOperand()) }
            }
        }
    }
}

/** Use the same feature gates, topic context and group matching as inline completion. Keep
 * the name being looked up separate: it may contain spaces, commas or other search syntax. */
fun Search.filterCompletion(operator: String, excluded: Boolean, participants: List<String>, query: String,
                            channels: List<Channel>, level: Int): SearchCompletion? {
    // The server accepts either emails or IDs in a group, never a mixture.
    if (participants.any { it != "me" && it.toLongOrNull() == null }) return null
    val prefix = buildString {
        if (excluded) append('-')
        append(operator).append(':')
        if (participants.isNotEmpty()) append(participants.joinToString(",")).append(',')
    }
    val input = if (operator == "topic") "$prefix $text" else prefix
    return Selection(input, prefix.length).searchCompletion(channels, level)?.copy(query = query)
}

/** Use the same token boundaries as Search, including inside an unfinished quoted operand.
 * Replace only the operand under the cursor, never a later filter or another DM participant. */
fun Selection.searchCompletion(channels: List<Channel>, level: Int): SearchCompletion? {
    val tokens = searchToken.findAll(text).takeWhile { it.range.first <= start }.toList()
    val current = tokens.lastOrNull()?.takeIf { start <= it.range.last + 1 } ?: return null
    // Let a typed name span words until a new operator. A chosen person is always an ID.
    val match = if (':' in current.value) current else tokens.lastOrNull { ':' in it.value } ?: return null
    val prefix = match.value.substringBefore(':')
    val operator = prefix.removePrefix("-").searchOperator()
    val from = match.range.first + prefix.length + 1
    if (start < from) return null
    val direct = operator == "dm" || operator == "dm-including"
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
        } ?: return null, excluded = prefix.startsWith('-'))
    }
    var left = from
    var right = current.range.last + 1
    val selected = mutableSetOf<Long>()
    if (direct) {
        left = text.lastIndexOf(',', start - 1).plus(1).coerceAtLeast(from)
        right = text.indexOf(',', start).takeIf { it in start until right } ?: right
        val others = text.substring(from, left) + text.substring(right, current.range.last + 1)
        for (person in others.split(',')) if (person.isNotEmpty() && person != "me") selected.add(person.toLongOrNull() ?: return null)
    }
    // Selecting a whole person offers replacements. A partial selection or one
    // spanning multiple operands must never overwrite adjacent filters.
    if (start != end && (!direct || start != left || end != right)) return null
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
    val knownPeople get() = cache.directory.cached.orEmpty()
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
            source is SearchSource.Topics && source.channel != null && changes.affectTopicList() -> load(source)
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
