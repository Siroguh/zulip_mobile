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
    val media: List<GalleryItem> = emptyList(),
) {
    // Only the conversation gallery uses a scoped search in this read-only window.
    val mediaChat = (feed as? Feed.Results)?.query?.scope
    internal val liveFeed = mediaChat?.let(Feed::Chat) ?: feed

    private fun includes(chat: Conversation, state: Workspace) = !chat.mutedDirect(state.mutedUsers) && when (feed) {
        Feed.Recent -> chat.visibility(state.policies, state.subscriptions) != TopicVisibility.Muted
        is Feed.Chat -> chat.key == feed.conversation.key
        else -> true
    }

    fun visible(state: Workspace): List<Message> {
        if (!state.mutesLoaded) return emptyList()
        mediaChat?.let { chat ->
            if (state.mediaConversation()?.key != chat.key) return emptyList()
            return messages.asReversed().filter { it.conversation.key == chat.key && it.sender.id !in state.mutedUsers }
        }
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
                                         private val cache: WorkspaceCache, private val downloads: Downloads,
                                         private val caughtUp: (Feed) -> Boolean) {
    private val mutable = MutableStateFlow<LookupPage?>(null)
    val state = mutable.asStateFlow()
    private val gallery = GalleryIndex(client.organization)
    private var current: LookupPage?
        get() = mutable.value
        set(value) {
            val next = if (value?.mediaChat != null) value.copy(media = gallery.items(value.visible(workspace()))) else value
            if (mutable.value?.mediaChat != null) {
                if (next?.mediaChat == null) gallery.clear()
                val panel = downloads.panel.value
                if (panel != null && !panel.saving && next?.media.orEmpty().none { it.file == panel.attachment }) downloads.close()
            }
            mutable.value = next
        }
    private var request: Job? = null
    private var results: LookupPage? = null
    private var refreshPending = false
    private val pending = mutableListOf<MessageUpdate>()
    internal var session = 0L
        private set

    private fun mediaQuery(visit: Long): Search? {
        if (current != null || cache.queue == null) return null
        val state = workspace()
        if (state.visit != visit || state.inspection != null || state.moving != null) return null
        val chat = state.mediaConversation() ?: return null
        return Search(SearchFilter.Attachment.syntax, chat).takeIf { it.issue(level()) == null }
    }

    fun canOpenMedia(visit: Long) = mediaQuery(visit) != null

    fun openMedia(visit: Long) {
        val query = mediaQuery(visit) ?: return
        val state = workspace()
        session++
        val page = LookupPage(Feed.Results(query))
        // A complete, current transcript already covers the entire search. An anchored
        // window or a partial preview cannot prove that there are no newer uploads.
        val feed = page.liveFeed
        val complete = if (caughtUp(feed) && !state.loading && state.problem == null)
            cache.forDisplay(feed, state, state.messages)?.takeIf { it.oldest && it.newest } else null
        load(page, local = complete)
    }

    fun selectMedia(file: Attachment) {
        val page = current ?: return
        val chat = page.mediaChat ?: return
        if (cache.queue == null || chat.key != workspace().mediaConversation()?.key || page.media.none { it.file == file }) return
        if (downloads.panel.value == null) downloads.open(file) else downloads.switchMedia(file)
    }

    internal fun checkMedia() {
        val page = current ?: return
        val chat = page.mediaChat ?: return
        if (workspace().mediaConversation()?.key != chat.key || cache.queue == null) close()
    }

    fun open() {
        val state = workspace()
        val thread = state.screen as? Screen.Thread ?: return
        if (!state.mutesLoaded || thread.chat.mutedDirect(state.mutedUsers) || state.inspection != null || state.moving != null) return
        if (current == null) session++
        results = null
        browse(Feed.Recent)
    }

    fun search(query: Search) {
        if (current == null || current?.mediaChat != null || query.text.isBlank() || query.scope != null || query.issue(level()) != null) return
        results = null
        load(LookupPage(Feed.Results(query), query.initialPosition() ?: Position.Latest))
    }

    fun read(message: Message, returnTo: LookupPosition? = null) {
        val page = current ?: return
        if (page.mediaChat != null || !page.canOpen(message, workspace())) return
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
            current?.feed is Feed.Results && current?.mediaChat == null -> open()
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
        if (page.mediaChat != null) {
            if (state.mediaConversation()?.key != page.mediaChat.key) close() else current = page
            return
        }
        if (owner.mutedDirect(state.mutedUsers)) return close()
        if ((page.feed as? Feed.Chat)?.conversation?.mutedDirect(state.mutedUsers) == true) return back()
    }

    private fun LookupPage.live(updates: List<MessageUpdate>, missing: () -> Unit = {}): LookupPage {
        val rows = messages.updated(liveFeed, updates, !newer, !more) { _, _ -> missing() }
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
        var incomplete = page.liveFeed.needsDestination(updates)
        val next = page.live(updates) { incomplete = true }
        if (next !== page) current = next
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
        val media = page.mediaChat
        if (media != null) {
            if (Change.Disconnected in changes || Change.Registered in changes || cache.queue == null) return close()
            if (page.problem == Problem.Credentials || page.problem == Problem.Forbidden || page.problem == Problem.MissingChannel) return
            if (invalidate || updates == null && (Change.History in changes || Change.NewMessage in changes)) {
                load(LookupPage(page.feed))
                return
            }
            if (updates == null) return
            // New rows and moves carry their destination. Apply them immediately, including
            // to in-flight pages, without checking unrelated traffic against a search.
            val relevant = updates.filter { update -> when (update) {
                is MessageUpdate.New -> update.message.conversation.key == media.key && "/user_uploads/" in update.message.html
                is MessageUpdate.React -> false
                is MessageUpdate.Flags -> update.flag == MessageUpdate.Flag.Collapsed || update.flag == MessageUpdate.Flag.HidePreviews
                else -> true
            } }
            if (relevant.isEmpty()) return
            // An edit can add an upload to a message outside the attachment results.
            if (relevant.none { it is MessageUpdate.Edit && it.move == null && it.html?.contains("/user_uploads/") == true &&
                    page.messages.messageById(it.id) == null }) return receive(page, relevant)
        }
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
                if (rows == null || refreshPending || pending.isNotEmpty() || media != null && rows.any { it.conversation.key != media.key }) refresh()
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

    private fun load(page: LookupPage, position: Position = page.position, local: Page? = null) {
        cancelRequest()
        val started = cache.revision
        current = page.copy(loading = true, problem = null, failedPosition = null)
        request = scope.launch {
            val older = position is Position.Before
            val newer = position is Position.After
            try {
                val limit = if (older || newer) historyPageSize else page.messages.size.coerceIn(historyPageSize, 999)
                val chat = page.mediaChat
                val response = when {
                    local != null -> local
                    chat != null -> client.messages(page.feed, position, limit)
                    else -> {
                        val cached = if (caughtUp(page.feed)) cache.adjacent(page.feed, position, limit) else null
                        cached ?: topics.load { client.messages(page.feed, position, limit) }
                    }
                }
                ensureActive()
                val rows = response.messages.withChannelPrivacy(workspace().subscriptions)
                if (chat != null) {
                    if (rows.any { it.id <= 0 || it.conversation.key != chat.key || it.match != null })
                        throw ChatFailure(Problem.Forbidden)
                    if (position is Position.Before && rows.any { it.id >= position.id } ||
                        (1 until rows.size).any { rows[it - 1].id >= rows[it].id }) throw ChatFailure(Problem.Server)
                    gallery.prepare(rows, workspace().mutedUsers)
                    if (cache.queue == null || workspace().mediaConversation()?.key != chat.key) return@launch close()
                }
                val messages = when {
                    older -> (rows + page.messages).distinctBy { it.id }
                    newer -> (page.messages + rows).distinctBy { it.id }
                    else -> rows
                }.updated(page.liveFeed, pending, if (older) !page.newer else response.newest, if (newer) !page.more else response.oldest) { _, _ ->
                    refreshPending = true
                }
                if (page.liveFeed.needsDestination(pending) || messages.isEmpty() && rows.isNotEmpty() && (!response.oldest || !response.newest))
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
