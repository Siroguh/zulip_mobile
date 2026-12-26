package chat.zurill.core

import kotlinx.coroutines.*

/** Only the active view's filters. A scoped search gets its exact destination from
 * a fresh lookup of the anchor; never reconstruct a chat from a label or query. */
sealed interface FeedView {
    data class Recent(val filter: RecentFilter) : FeedView
    data class Channels(val filter: ChannelFilter) : FeedView
    data class Direct(val query: String) : FeedView
    data class Topics(val filter: TopicFilter) : FeedView
    data class Inbox(val filter: InboxFilter) : FeedView
    data class Results(val text: String, val scoped: Boolean, val audience: Set<Long>?) : FeedView
    data object Timeline : FeedView
    data object Thread : FeedView
}

/** For a transcript the message ID replaces the list index. Keep its original
 * conversation key as a constraint, including for mixed feeds and searches. */
data class FeedPlace(val at: ReadingPlace, val view: FeedView, val position: BrowserPosition? = null,
                     val window: Int = historyPageSize) {
    override fun toString() = "FeedPlace(tab=${at.tab})"
}

class FeedStorage(val initial: FeedPlace?, val save: suspend (FeedPlace?) -> Unit)

/** A single encrypted record, independent of the opt-in offline message copy. */
internal class FeedBookmarks(storage: FeedStorage, private val scope: CoroutineScope) {
    private val save = storage.save
    private var last = storage.initial
    private var failed = false
    private var write: Job? = null

    fun remember(place: FeedPlace?, immediate: Boolean) {
        if (!failed && place == last && (!immediate || write?.isActive != true)) return
        failed = false
        last = place
        write?.cancel()
        write = scope.launch {
            if (!immediate) delay(900)
            try {
                save(place)
            } catch (_: Exception) {
                ensureActive() // A failed bookmark must never block sign-in or navigation.
                failed = true
            }
        }
    }
}

private fun Workspace.canResume(chat: Conversation): Boolean = chat.key !in topicMoves && when (chat) {
    is Conversation.Direct -> chat.people.none { it.id in mutedUsers }
    is Conversation.Thread -> subscriptions[chat.channel.id]?.channel?.name == chat.channel.name &&
        chat.visibility(policies, subscriptions) != TopicVisibility.Muted
}

private fun Screen.Results.canResumeEmpty() = query.scope == null && !query.followsMessage &&
    sharedAudience == null && query.terms.none { it.operator == "dm" }

internal fun Workspace.feedPlace(message: Long?, offset: Int, browser: BrowserPosition?): FeedPlace? {
    val size = messages.size.coerceIn(historyPageSize, 999)
    val view = when (val route = screen) {
        is Screen.Home -> return when (route.tab) {
            Tab.Recent -> FeedPlace(ReadingPlace(), FeedView.Recent(recentFilter), browser, size)
            Tab.Direct -> FeedPlace(ReadingPlace(Tab.Direct), FeedView.Direct(directFilter), browser, size)
            Tab.Channels -> FeedPlace(ReadingPlace(Tab.Channels), FeedView.Channels(channelFilter), browser)
        }
        is Screen.Topics -> return FeedPlace(ReadingPlace(Tab.Channels, route.channel.id), FeedView.Topics(topicFilter), browser)
        is Screen.Results -> {
            if (route.inbox) return FeedPlace(ReadingPlace(), FeedView.Inbox(inboxFilter), browser, size)
            FeedView.Results(route.query.text, route.query.scope != null, route.sharedAudience)
        }
        is Screen.Timeline -> FeedView.Timeline
        is Screen.Thread -> FeedView.Thread
        Screen.Directory -> return null
    }
    val route = screen
    val row = message?.let(::transcriptMessage)
    if (row == null && route !is Screen.Timeline) {
        // A completed, empty organization search still has meaningful filters.
        // A scoped or moving search needs a message to prove its destination.
        if (messages.isEmpty() && !loading && route is Screen.Results && route.canResumeEmpty())
            return FeedPlace(ReadingPlace(), view)
        return null
    }
    val channel = route.channelContext?.id
    val tab = when {
        channel != null -> Tab.Channels
        route is Screen.Timeline && route.direct || route is Screen.Thread -> Tab.Direct
        else -> Tab.Recent
    }
    if (row == null) return FeedPlace(ReadingPlace(tab, channel), view).takeIf { messages.isEmpty() && !loading }
    if (row.id <= 0 || row.collapsed || row.sender.id in mutedUsers || !canResume(row.conversation)) return null
    val scope = when (route) {
        is Screen.Thread -> route.chat
        is Screen.Results -> route.query.scope
        else -> null
    }
    if (scope != null && scope.key != row.conversation.key) return null
    return FeedPlace(ReadingPlace(tab, channel, row.id), view, BrowserPosition(0, offset, row.conversation.key))
}

internal data class RestoredFeed(val state: Workspace, val page: Page? = null)

/** Runs before publishing the query or any destination. Only the server can
 * establish membership in a narrow, and a nearby message isn't an exact hit. */
internal suspend fun FeedPlace.resolve(client: ChatClient, live: Workspace, level: Int): RestoredFeed? {
    val channel = at.channel?.let { live.subscriptions[it]?.channel ?: return null }
    val target = at.message
    val key = position?.conversation
    suspend fun destination(): Conversation? {
        val chat = client.messageConversation(target ?: return null)
        currentCoroutineContext().ensureActive()
        if (chat.key != key || !live.canResume(chat)) return null
        return if (chat is Conversation.Thread) chat.copy(channel = live.subscriptions.getValue(chat.channel.id).channel) else chat
    }
    val state = when (view) {
        is FeedView.Recent -> Workspace(recentFilter = view.filter)
        is FeedView.Direct -> Workspace(Screen.Home(Tab.Direct), directFilter = view.query)
        is FeedView.Channels -> Workspace(Screen.Home(Tab.Channels), channelFilter = view.filter)
        is FeedView.Topics -> Workspace(Screen.Topics(channel ?: return null), topicFilter = view.filter)
        is FeedView.Inbox -> Workspace(Screen.Results(Search("is:unread in:home"), inbox = true), inboxFilter = view.filter)
        FeedView.Timeline -> Workspace(Screen.Timeline(channel, direct = at.tab == Tab.Direct))
        FeedView.Thread -> Workspace(Screen.Thread(destination() ?: return null, target))
        is FeedView.Results -> {
            val query = Search(view.text, if (view.scoped) destination() ?: return null else null)
            if (query.text.isBlank() || query.issue(level) != null || view.audience?.any { it in live.mutedUsers } == true ||
                !view.audience.isNullOrEmpty() && client.me.id !in view.audience) return null
            Workspace(Screen.Results(query, sharedAudience = view.audience))
        }
    }
    val route = state.screen
    val feed = state.feed
    if (route is Screen.Home || route is Screen.Topics || route is Screen.Results && route.inbox) {
        val page = if (feed != null && window > historyPageSize) client.messages(feed, Position.Latest, window) else null
        return RestoredFeed(state.copy(browserPosition = position), page)
    }
    if (target == null) return when {
        route is Screen.Results && route.canResumeEmpty() -> RestoredFeed(state)
        route is Screen.Timeline -> RestoredFeed(state.copy(pausedForLink = true))
        else -> null
    }
    if (key == null || feed == null) return null
    val page = client.messages(feed, Position.Around(target), historyPageSize)
    currentCoroutineContext().ensureActive()
    if (route is Screen.Results) route.checkAudience(page, client.me.id, live.mutedUsers)
    val visible = state.copy(messages = page.messages, subscriptions = live.subscriptions, topicSettings = live.topicSettings,
        mutedUsers = live.mutedUsers).transcriptMessage(target) ?: return null
    if (visible.conversation.key != key || visible.collapsed || visible.sender.id in live.mutedUsers ||
        !live.canResume(visible.conversation)) return null
    val exact = route is Screen.Thread || route is Screen.Results && (route.query.scope != null || route.query.followsMessage ||
        route.query.terms.any { it.operator == "dm" && !it.negated })
    if (exact && page.messages.any { it.conversation.key != key }) return null
    return RestoredFeed(state.copy(feedAnchor = target, feedOffset = requireNotNull(position).offset,
        pausedForLink = route !is Screen.Results), page)
}
