package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ConversationResults(
    val query: String,
    val channels: List<Channel> = emptyList(),
    val directs: List<Conversation.Direct> = emptyList(),
    val topics: List<Conversation.Thread> = emptyList(),
    val loading: Boolean = false,
    val remaining: Int = 0,
    val problem: Problem? = null,
    val waiting: Boolean = false,
    val limited: Boolean = false,
)

private const val batchSize = 8
private const val resultLimit = 50
private const val debounceMillis = 240L

/** Search joined destinations on device. Retain only matches as the user requests more channels. */
class ConversationSearch internal constructor(
    private val client: ChatClient, private val scope: CoroutineScope, private val cache: WorkspaceCache,
    private val directs: DirectConversations, private val workspace: () -> Workspace,
    private val subscriptionsReady: () -> Boolean, private val refreshSubscriptions: suspend () -> Unit,
    private val openChannel: (Channel) -> Unit, private val openChat: (Conversation) -> Unit,
) {
    private val mutable = MutableStateFlow<ConversationResults?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var active: Query? = null

    fun search(text: String, emptyTopic: String) {
        request?.cancel()
        val query = Query(text, emptyTopic, active?.takeIf { it.current() })
        active = query
        query.start()
    }

    fun close() {
        request?.cancel()
        active = null
        mutable.value = null
    }

    /** Access changes invalidate even matches from channels evicted from the shared cache. */
    internal fun sync() {
        val query = active ?: return
        if (!query.current()) search(query.text, query.emptyTopic)
    }

    internal fun receiveTopics(activity: Map<Long, TopicActivity>) {
        sync()
        active?.arrivals(activity)
    }

    fun more() {
        val query = active ?: return
        if (query.current() && !query.result.loading && query.result.remaining > 0) query.load()
    }

    fun retry() {
        val query = active ?: return
        if (!query.current() || query.result.loading || query.result.problem == null) return
        if (!subscriptionsReady()) query.start() else query.load(retry = true)
    }

    fun choose(channel: Channel) {
        val query = active ?: return
        if (!query.current() || channel !in query.result.channels) return
        close()
        openChannel(channel)
    }

    fun choose(chat: Conversation) {
        val query = active ?: return
        if (!query.current()) return
        when (chat) {
            is Conversation.Direct -> if (chat !in query.result.directs) return
            is Conversation.Thread -> if (chat !in query.result.topics) return
        }
        close()
        openChat(chat)
    }

    private data class Hit(val thread: Conversation.Thread, val last: Long, val rank: Int)

    private inner class Query(val text: String, val emptyTopic: String, previous: Query?) {
        private val source = workspace()
        private val index = directs.index.value
        private val revision = cache.revision
        private val ready = subscriptionsReady()
        private val keyword = text.trim()
        private val words = keyword.suggestionWords()
        private val empty = source.topicRules.emptyLabel ?: emptyTopic
        private val pending = ArrayDeque<Channel>()
        private val failed = ArrayDeque<Channel>()
        private val denied: MutableSet<Long> = previous?.denied?.toMutableSet() ?: mutableSetOf()
        private var hits = emptyList<Hit>()
        // Reuse the prepared directory while typing within the same live snapshot.
        private val joined: List<Subscription> = previous?.joined ?: source.orderedSubscriptions
        private var names: Map<Long, Person> = previous?.names ?: directs.names(index)
        private var conversations: List<Conversation.Direct> = previous?.conversations ?: index.resolve(client.me, names, source.mutedUsers)
        private var resolveNames: Boolean = previous?.resolveNames ?: index.ids.any { it !in names }
        var result = ConversationResults(text)
            private set(value) { field = value; mutable.value = value }

        fun current(): Boolean {
            val now = workspace()
            return revision == cache.revision && ready == subscriptionsReady() && index === directs.index.value &&
                source.subscriptions === now.subscriptions && source.topicSettings == now.topicSettings &&
                source.mutedUsers == now.mutedUsers && source.mutesLoaded == now.mutesLoaded &&
                source.topicMoves === now.topicMoves && source.topicRules.emptyLabel == now.topicRules.emptyLabel
        }

        private fun rank(name: String) = when {
            name.equals(keyword, true) -> 0
            name.startsWith(keyword, true) -> 1
            else -> 2
        }

        private fun showDirects() {
            val matches = conversations.matchingDirects(keyword)
                .sortedBy { chat -> chat.people.minOf { rank(it.name) } }
            result = result.copy(directs = matches.take(resultLimit), limited = result.limited || matches.size > resultLimit)
        }

        private fun showChannels() {
            val matches = joined.filter { row -> !row.options.muted && row.channel.id !in denied &&
                words.all { "#${row.channel.name}".contains(it, true) } }
                .map { it.channel }.sortedBy { rank(if (keyword.startsWith('#')) "#${it.name}" else it.name) }
            result = result.copy(channels = matches.take(resultLimit), limited = result.limited || matches.size > resultLimit)
        }

        private fun priority(channel: Channel): Int {
            val label = "#${channel.name}"
            return when {
                words.any { label.equals(it, true) } -> 0
                words.any { it.startsWith('#') && label.startsWith(it, true) } -> 1
                words.any { channel.name.equals(it, true) } -> 2
                words.any { channel.name.contains(it, true) } -> 3
                else -> 4
            }
        }

        fun start() {
            if (keyword.isEmpty() || !source.mutesLoaded || cache.queue == null) {
                result = ConversationResults(text, waiting = keyword.isNotEmpty())
                return
            }
            if (!ready) {
                result = ConversationResults(text, loading = true)
                request = scope.launch {
                    delay(debounceMillis)
                    try {
                        refreshSubscriptions() // Publishing the new snapshot restarts the search.
                    } catch (e: ChatFailure) {
                        ensureActive()
                        result = result.copy(loading = false, problem = e.problem)
                    }
                }
                return
            }
            result = ConversationResults(text, loading = true)
            showChannels()
            showDirects()

            val exceptions = source.topicSettings.entries.values.filter { it.visibility == TopicVisibility.Followed ||
                it.visibility == TopicVisibility.Unmuted }.mapTo(mutableSetOf()) { it.channel }
            val channels = joined.filter { !it.options.muted || it.channel.id in exceptions }.map { it.channel }
                .groupBy(::priority).toSortedMap().values.flatten()
            // Check every warm list. A new keystroke must not automatically advance to a new batch.
            val cached = channels.mapNotNull { channel -> cache.cachedTopics(channel)?.let { channel to it } }
            val warm = cached.mapTo(mutableSetOf()) { it.first.id }
            pending.addAll(channels.filterNot { it.id in warm })
            load(cached = cached, count = channels.take(batchSize).count { it.id !in warm })
        }

        private fun matching(channel: Channel, rows: List<Topic>, job: Job? = null): List<Hit> {
            val terms = words.filterNot { "#${channel.name}".contains(it, true) }
            // Zulip and TopicActivity both order topics newest first. Bound memory even
            // when the query matches a channel name and therefore every topic in it.
            val groups = List(3) { mutableListOf<Hit>() }
            for ((i, topic) in rows.withIndex()) {
                if (i % 256 == 0) job?.ensureActive()
                val label = topic.name.ifEmpty { empty }
                if (!terms.all { label.contains(it, true) }) continue
                val rank = rank(label)
                if (groups[rank].size > resultLimit) continue
                val thread = Conversation.Thread(channel, topic.name)
                if (thread.key in source.topicMoves || thread.visibility(source.policies, source.subscriptions) == TopicVisibility.Muted)
                    continue
                groups[rank].add(Hit(thread, topic.lastMessageId, rank))
            }
            return groups.flatten().take(resultLimit + 1)
        }

        private val order = compareBy<Hit> { it.rank }.thenByDescending { it.last }

        private fun merge(additions: List<Hit>) {
            if (additions.isEmpty()) return
            val combined = (hits + additions).sortedByDescending { it.last }.distinctBy { it.thread.key }.sortedWith(order)
            hits = combined.take(resultLimit)
            result = result.copy(topics = hits.map { it.thread }, limited = result.limited || combined.size > resultLimit)
        }

        fun arrivals(activity: Map<Long, TopicActivity>) {
            if (keyword.isEmpty() || !ready || !source.mutesLoaded || cache.queue == null) return
            for ((id, update) in activity) {
                if (id in denied) continue
                val channel = source.subscriptions[id]?.channel ?: continue
                merge(matching(channel, update.merge(emptyList())))
            }
        }

        private suspend fun include(channel: Channel, rows: List<Topic>) {
            val matches = if (rows.size < 512) matching(channel, rows)
                else withContext(Dispatchers.Default) { matching(channel, rows, coroutineContext.job) }
            currentCoroutineContext().ensureActive()
            merge(matches)
        }

        private suspend fun resolveParticipants() {
            try {
                val resolved = directs.complete(index, names)
                if (resolved !== names) {
                    names = resolved
                    conversations = index.resolve(client.me, names, source.mutedUsers)
                    showDirects()
                }
                resolveNames = false
            } catch (e: ChatFailure) {
                currentCoroutineContext().ensureActive()
                result = result.copy(problem = e.problem)
            }
        }

        private suspend fun loadTopics(batch: ArrayDeque<Channel>) {
            while (batch.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                val channel = batch.removeFirst()
                try {
                    include(channel, cache.lookupTopics(channel, client, retry = false))
                    if (denied.remove(channel.id)) showChannels()
                } catch (e: ChatFailure) {
                    currentCoroutineContext().ensureActive()
                    failed += channel
                    if (e.problem == Problem.Forbidden || e.problem == Problem.MissingChannel) {
                        denied += channel.id
                        hits = hits.filterNot { it.thread.channel == channel }
                        result = result.copy(topics = hits.map { it.thread }, problem = Problem.Forbidden)
                        showChannels()
                    } else result = result.copy(problem = e.problem)
                    if (e.problem == Problem.RateLimit || e.problem == Problem.Network || e.problem == Problem.Credentials) {
                        failed.addAll(batch)
                        batch.clear()
                    }
                }
            }
        }

        fun load(cached: List<Pair<Channel, List<Topic>>> = emptyList(), count: Int = batchSize, retry: Boolean = false) {
            val queue = if (retry) failed else pending
            val batch = ArrayDeque(List(minOf(count, queue.size)) { queue.removeFirst() })
            result = result.copy(loading = true, problem = result.problem.takeIf { failed.isNotEmpty() })
            request = scope.launch {
                for ((channel, rows) in cached) include(channel, rows)
                if (batch.isNotEmpty() || resolveNames) delay(debounceMillis)
                coroutineScope {
                    if (resolveNames) launch { resolveParticipants() }
                    // Both workers dequeue on the store's UI dispatcher.
                    repeat(2) { launch { loadTopics(batch) } }
                }
                ensureActive()
                result = result.copy(loading = false, remaining = pending.size)
            }
        }
    }
}
