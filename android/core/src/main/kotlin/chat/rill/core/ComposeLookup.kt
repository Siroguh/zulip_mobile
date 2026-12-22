package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** The upper edge of a Recent or search list before opening a conversation. */
data class LookupPosition(val id: Long, val offset: Int) {
    fun indexIn(newestFirst: List<Message>) = newestFirst.binarySearch { id.compareTo(it.id) }
}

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
    val returnTo: LookupPosition? = null,
) {
    private fun includes(chat: Conversation, state: Workspace) = !chat.mutedDirect(state.mutedUsers) && when (feed) {
        Feed.Recent -> chat.visibility(state.policies, state.subscriptions) != TopicVisibility.Muted
        is Feed.Chat -> chat.key == feed.conversation.key
        else -> true
    }

    fun visible(state: Workspace): List<Message> {
        if (!state.mutesLoaded) return emptyList()
        if (feed is Feed.Results && state.mutedUsers.isEmpty()) return messages.asReversed()
        val rows = if (feed is Feed.Chat) messages else messages.asReversed()
        val seen = if (feed == Feed.Recent) mutableSetOf<String>() else null
        return rows.filter { includes(it.conversation, state) && seen?.add(it.conversation.key) != false }
    }

    internal fun canOpen(message: Message, state: Workspace): Boolean {
        if (!state.mutesLoaded || feed is Feed.Chat || !includes(message.conversation, state)) return false
        val index = messages.binarySearchBy(message.id) { it.id }
        if (index < 0 || messages[index] !== message) return false
        // A live arrival may have replaced this conversation’s Recent heading since the tap.
        if (feed == Feed.Recent) for (i in messages.lastIndex downTo index + 1) {
            if (messages[i].conversation.key == message.conversation.key) return false
        }
        return true
    }
}

class ComposeLookup internal constructor(private val client: ChatClient, private val scope: CoroutineScope, private val topics: TopicLinks,
                                         private val workspace: () -> Workspace, private val level: () -> Int,
                                         private val cache: WorkspaceCache, private val caughtUp: (Feed) -> Boolean) {
    private val mutable = MutableStateFlow<LookupPage?>(null)
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var request: Job? = null
    private var results: LookupPage? = null
    private var refreshPending = false
    private val pending = mutableListOf<MessageUpdate>()
    internal var session = 0L
        private set

    fun open() {
        val state = workspace()
        val thread = state.screen as? Screen.Thread ?: return
        if (!state.mutesLoaded || thread.chat.mutedDirect(state.mutedUsers) || state.inspection != null || state.moving != null) return
        if (current == null) session++
        results = null
        browse(Feed.Recent)
    }

    fun search(query: Search) {
        if (current == null || query.text.isBlank() || query.scope != null || query.issue(level()) != null) return
        results = null
        load(LookupPage(Feed.Results(query), query.initialPosition() ?: Position.Latest))
    }

    fun read(message: Message, returnTo: LookupPosition? = null) {
        val page = current ?: return
        if (!page.canOpen(message, workspace())) return
        results = page.copy(anchor = message.id, returnTo = returnTo)
        browse(Feed.Chat(message.conversation), message.takeIf { page.feed is Feed.Results })
    }

    private fun browse(feed: Feed, hit: Message? = null) {
        val cached = when {
            !caughtUp(feed) -> null
            hit == null -> cache.forDisplay(feed, workspace())
            else -> cache.around(hit, workspace())
        }
        val position = hit?.let { Position.Around(it.id) } ?: Position.Latest
        if (cached != null) {
            cancelRequest()
            current = LookupPage(feed, position, messages = cached.messages.withChannelPrivacy(workspace().subscriptions),
                more = !cached.oldest && cached.messages.isNotEmpty(), limited = cached.historyLimited, anchor = hit?.id, loading = false)
        } else if (hit != null) {
            load(LookupPage(feed, position))
        } else {
            val preview = if (feed is Feed.Chat) cache.preview(feed) else emptyList()
            load(LookupPage(feed, messages = preview.withChannelPrivacy(workspace().subscriptions)))
        }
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

    private fun cancelRequest() {
        request?.cancel()
        request = null
        pending.clear()
        refreshPending = false
    }

    fun close() {
        cancelRequest()
        results = null
        current = null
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

    private fun LookupPage.live(updates: List<MessageUpdate>, missing: () -> Unit = {}): LookupPage {
        val rows = messages.updated(feed, updates, !newer, !more) { _, _ -> missing() }
        if (rows === messages) return this
        val next = copy(messages = rows, more = more && rows.isNotEmpty(), newer = newer && rows.isNotEmpty())
        val position = returnTo ?: return next
        if (!updates.hasRevisions()) return next
        val visible = next.visible(workspace())
        if (position.indexIn(visible) >= 0) return next
        val neighbor = visible.firstOrNull { it.id < position.id } ?: visible.lastOrNull()
        return next.copy(returnTo = neighbor?.let { LookupPosition(it.id, 0) })
    }

    private fun receive(page: LookupPage, updates: List<MessageUpdate>) {
        if (page.loading && !refreshPending) {
            if (pending.size + updates.size > 1000) refreshPending = true else pending.addAll(updates)
        }
        // Until an anchored page arrives we don't know whether its window reaches
        // the live tail. Position the list on the hit before showing newer arrivals.
        if (page.loading && page.position != Position.Latest && page.messages.isEmpty()) return
        var incomplete = page.feed.needsDestination(updates)
        current = page.live(updates) { incomplete = true }
        if (incomplete || current?.messages?.isEmpty() == true && (page.more || page.newer)) {
            if (page.loading) refreshPending = true else refresh()
        }
    }

    internal fun confirm(update: MessageUpdate) {
        val page = current ?: return
        val updates = listOf(update)
        results = results?.live(updates)
        receive(page, updates)
    }

    internal fun apply(changes: Set<Change>) {
        val page = current ?: return
        if (Change.AccessDenied in changes) return close()
        val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items?.resolveArrivals(workspace().subscriptions)
        val invalidate = changes.any { it == Change.Registered || it == Change.Channels || it is Change.Subscriptions ||
            it == Change.People || it == Change.AccountChanged || it == Change.Groups || it is Change.Retention ||
            (it is Change.TopicMoves || it is Change.MessageLinks) && updates == null || it is Change.Linkifiers }
        val visibility = changes.any { it is Change.Visibility }
        if (!invalidate && updates == null && !visibility && Change.History !in changes && Change.NewMessage !in changes) return
        // A search's membership and highlights are server-defined. Recent is filtered
        // locally, so it can also stay live behind an open conversation.
        fun incremental(feed: Feed) = !invalidate && feed !is Feed.Results &&
            (updates != null || Change.History !in changes && Change.NewMessage !in changes)
        results = results?.let { saved ->
            if (incremental(saved.feed) && !saved.feed.needsDestination(updates.orEmpty())) {
                val next = saved.live(updates.orEmpty())
                if (next.messages.isNotEmpty() || !saved.more && !saved.newer) return@let next
            }
            // Return to the selected hit, even if it came from an older page that we invalidated.
            val position = if (saved.feed is Feed.Results) saved.anchor?.let(Position::Around) else null
            LookupPage(saved.feed, position ?: saved.position, anchor = saved.anchor)
        }
        if (incremental(page.feed) && page.problem == null) {
            receive(page, updates.orEmpty())
            return
        }
        if (invalidate) return load(LookupPage(page.feed, page.position, anchor = page.anchor))
        if (updates != null && page.feed is Feed.Results && !page.loading && page.problem == null && !visibility) {
            val search = Workspace(screen = Screen.Results(page.feed.query), messages = page.messages, more = page.more,
                newer = page.newer, loading = false)
            current = page.live(updates).copy(loading = true)
            request = scope.launch {
                val rows = try { search.updatedSearch(client, updates) } catch (_: ChatFailure) { null }
                ensureActive()
                if (rows == null || refreshPending) refresh()
                else current = page.copy(messages = rows.withChannelPrivacy(workspace().subscriptions))
            }
            return
        }
        if (updates != null) {
            current = page.live(updates)
            if (page.loading) pending.addAll(updates)
        }
        if (page.loading) refreshPending = true else refresh()
    }

    private fun load(page: LookupPage, position: Position = page.position) {
        cancelRequest()
        val started = cache.revision
        current = page.copy(loading = true, problem = null, failedPosition = null)
        request = scope.launch {
            val older = position is Position.Before
            val newer = position is Position.After
            try {
                val limit = if (older || newer) historyPageSize else page.messages.size.coerceIn(historyPageSize, 999)
                val cached = if (caughtUp(page.feed)) cache.adjacent(page.feed, position, limit) else null
                val response = cached ?: topics.load { client.messages(page.feed, position, limit) }
                val rows = response.messages.withChannelPrivacy(workspace().subscriptions)
                val messages = when {
                    older -> (rows + page.messages).distinctBy { it.id }
                    newer -> (page.messages + rows).distinctBy { it.id }
                    else -> rows
                }.updated(page.feed, pending, if (older) !page.newer else response.newest, if (newer) !page.more else response.oldest) { _, _ ->
                    refreshPending = true
                }
                if (page.feed.needsDestination(pending) || messages.isEmpty() && rows.isNotEmpty() && (!response.oldest || !response.newest))
                    refreshPending = true
                val anchor = when (position) {
                    is Position.Around -> position.id
                    is Position.Date -> response.anchor ?: rows.firstOrNull { it.timestamp >= position.at }?.id
                    else -> page.anchor
                }
                if (!refreshPending && position == Position.Latest && page.feed !is Feed.Results && caughtUp(page.feed))
                    cache.rememberLatest(page.feed, response.copy(messages = messages), started)
                current = page.copy(messages = messages, loading = false, problem = null, failedPosition = null, anchor = anchor,
                    more = messages.isNotEmpty() && (if (newer) page.more else !response.oldest && rows.isNotEmpty()),
                    newer = messages.isNotEmpty() && (if (older) page.newer else !response.newest && rows.isNotEmpty()),
                    limited = if (newer) page.limited else response.oldest && response.historyLimited)
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Server
                if (problem == Problem.Credentials || problem == Problem.Forbidden || problem == Problem.MissingChannel) {
                    cache.invalidateMessages()
                    results = null
                    refreshPending = false
                    current = LookupPage(page.feed, page.position, loading = false, problem = problem)
                } else current = if (older || newer) page.live(pending).copy(loading = false, problem = problem, failedPosition = position)
                    else LookupPage(page.feed, page.position, loading = false, problem = problem)
            }
            pending.clear()
            if (refreshPending) refresh()
        }
    }
}
