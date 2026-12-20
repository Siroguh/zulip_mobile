package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A read-only message window. Only the original conversation owns a draft, typing and sends. */
data class LookupPage(
    val feed: Feed,
    val position: Position = Position.Latest,
    val messages: List<Message> = emptyList(),
    val more: Boolean = false,
    val newer: Boolean = false,
    val limited: Boolean = false,
    val anchor: Long? = null,
    val loading: Boolean = true,
    val problem: Problem? = null,
    internal val failedPosition: Position? = null,
) {
    fun visible(state: Workspace): List<Message> {
        if (!state.mutesLoaded) return emptyList()
        val rows = messages.filterNot { it.conversation.mutedDirect(state.mutedUsers) }
        return when (feed) {
            Feed.Recent -> rows.asReversed().filterNot { it.conversation.visibility(state.policies, state.subscriptions) == TopicVisibility.Muted }
                .distinctBy { it.conversation.key }
            is Feed.Chat -> rows.filter { it.conversation.key == feed.conversation.key }
            else -> rows.asReversed()
        }
    }
}

class ComposeLookup internal constructor(private val client: ChatClient, private val scope: CoroutineScope, private val topics: TopicLinks,
                                         private val workspace: () -> Workspace, private val level: () -> Int) {
    private val mutable = MutableStateFlow<LookupPage?>(null)
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var request: Job? = null
    private var results: LookupPage? = null
    private var refreshPending = false
    internal var session = 0L
        private set

    fun open() {
        val state = workspace()
        val thread = state.screen as? Screen.Thread ?: return
        if (!state.mutesLoaded || thread.chat.mutedDirect(state.mutedUsers) || state.inspection != null || state.moving != null) return
        if (current == null) session++
        results = null
        load(LookupPage(Feed.Recent))
    }

    fun search(query: Search) {
        if (current == null || query.text.isBlank() || query.scope != null || query.issue(level()) != null) return
        results = null
        load(LookupPage(Feed.Results(query), query.initialPosition() ?: Position.Latest))
    }

    fun read(message: Message) {
        val page = current ?: return
        if (page.feed is Feed.Chat || page.visible(workspace()).none { it === message }) return
        results = page.copy(anchor = message.id)
        val position = if (page.feed == Feed.Recent) Position.Latest else Position.Around(message.id)
        load(LookupPage(Feed.Chat(message.conversation), position))
    }

    fun back() {
        val previous = results
        when {
            previous != null -> {
                close()
                current = previous
                if (previous.loading) refresh()
            }
            current?.feed is Feed.Results -> open()
            else -> close()
        }
    }

    fun close() {
        request?.cancel()
        results = null
        current = null
        refreshPending = false
    }

    fun older() {
        val page = current ?: return
        if (page.more && !page.loading) load(page, Position.Before(page.messages.first().id))
    }

    fun newer() {
        val page = current ?: return
        if (page.newer && !page.loading) load(page, Position.After(page.messages.last().id))
    }

    fun refresh() { current?.let { load(it) } }

    fun retry() {
        val page = current ?: return
        if (!page.loading && page.problem != null) load(page, page.failedPosition ?: page.position)
    }

    internal fun checkAudience() {
        val page = current ?: return
        val state = workspace()
        val owner = (state.screen as? Screen.Thread)?.chat ?: return close()
        if (owner.mutedDirect(state.mutedUsers)) return close()
        if ((page.feed as? Feed.Chat)?.conversation?.mutedDirect(state.mutedUsers) == true) return back()
    }

    internal fun apply(changes: Set<Change>) {
        val page = current ?: return
        if (changes.none { it == Change.History || it == Change.Registered || it == Change.Channels || it == Change.NewMessage ||
                it is Change.TopicMoves || it is Change.Visibility || it is Change.Linkifiers }) return
        results = results?.let { saved ->
            // Return to the selected hit, even if it came from an older page that we invalidated.
            val position = if (saved.feed is Feed.Results) saved.anchor?.let(Position::Around) else null
            LookupPage(saved.feed, position ?: saved.position, anchor = saved.anchor)
        }
        if (page.loading) refreshPending = true else refresh()
    }

    private fun load(page: LookupPage, position: Position = page.position) {
        request?.cancel()
        refreshPending = false
        current = page.copy(loading = true, problem = null, failedPosition = null)
        request = scope.launch {
            val older = position is Position.Before
            val newer = position is Position.After
            try {
                val limit = if (older || newer) 75 else page.messages.size.coerceIn(75, 999)
                val response = topics.load { client.messages(page.feed, position, limit) }
                val rows = response.messages
                val messages = when {
                    older -> (rows + page.messages).distinctBy { it.id }
                    newer -> (page.messages + rows).distinctBy { it.id }
                    else -> rows
                }
                val anchor = when (position) {
                    is Position.Around -> position.id
                    is Position.Date -> response.anchor ?: rows.firstOrNull { it.timestamp >= position.at }?.id
                    else -> page.anchor
                }
                current = page.copy(messages = messages, loading = false, problem = null, failedPosition = null, anchor = anchor,
                    more = if (newer) page.more else !response.oldest && rows.isNotEmpty(),
                    newer = if (older) page.newer else !response.newest && rows.isNotEmpty(),
                    limited = if (newer) page.limited else response.oldest && response.historyLimited)
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Server
                current = if (older || newer) page.copy(loading = false, problem = problem, failedPosition = position)
                    else LookupPage(page.feed, page.position, loading = false, problem = problem)
            }
            if (refreshPending) refresh()
        }
    }
}
