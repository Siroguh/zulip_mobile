package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val combinedKey = "combined"
private const val windowLimit = 150
private const val maxWindows = 20
private const val maxRows = 1200

/** Only operations with an explicit end state can safely be applied twice (HTTP + event). */
sealed interface MessageUpdate {
    data class New(val message: Message, val localId: String? = null) : MessageUpdate {
        override fun toString() = "New(id=${message.id})"
    }
    data class Flags(val ids: Set<Long>, val flag: Flag, val enabled: Boolean, val all: Boolean = false) : MessageUpdate
    data class React(val id: Long, val reaction: Reaction, val add: Boolean) : MessageUpdate
    data class Delete(val ids: Set<Long>) : MessageUpdate
    data class Edit(val id: Long, val flags: MessageFlags, val html: String? = null, val action: Boolean? = null,
                    val renderingOnly: Boolean = false, val move: MessageMoveUpdate? = null) : MessageUpdate {
        override fun toString() = "Edit(id=$id, renderingOnly=$renderingOnly, moved=${move?.ids?.size})"
    }
    enum class Flag { Read, Starred, Collapsed, HidePreviews }
}

internal fun Message.apply(update: MessageUpdate): Message = when (update) {
    is MessageUpdate.New, is MessageUpdate.Delete -> this
    is MessageUpdate.Edit -> update.applyTo(this) ?: this
    is MessageUpdate.Flags -> if (!update.all && id !in update.ids) this else when (update.flag) {
        MessageUpdate.Flag.Read -> withMetadata(unread = !update.enabled)
        MessageUpdate.Flag.Starred -> withMetadata(starred = update.enabled)
        MessageUpdate.Flag.Collapsed -> withMetadata(collapsed = update.enabled)
        MessageUpdate.Flag.HidePreviews -> if (previewsHidden == update.enabled) this else copy(previewsHidden = update.enabled)
    }
    is MessageUpdate.React -> if (id != update.id) this else {
        val reaction = update.reaction
        val before = reactions.find { it.userId == reaction.userId && it.emoji.sameReaction(reaction.emoji) }
        when {
            before == null && update.add -> withMetadata(reactions = reactions + reaction)
            before != null && !update.add -> withMetadata(reactions = reactions - before)
            before != null && before.emoji.code.isEmpty() && reaction.emoji.code.isNotEmpty() ->
                withMetadata(reactions = reactions.map { if (it === before) reaction else it })
            else -> this
        }
    }
}

private fun Feed.includes(message: Message) = when (this) {
    Feed.Recent -> true
    Feed.Directs -> message.conversation is Conversation.Direct
    is Feed.ChannelHistory -> (message.conversation as? Conversation.Thread)?.channel?.id == channel.id
    is Feed.Chat -> message.conversation.key == conversation.key
    is Feed.Results -> false // membership and highlighting belong to the server
}

internal fun Feed.includes(thread: Conversation.Thread) = when (this) {
    Feed.Recent -> true
    Feed.Directs -> false
    is Feed.ChannelHistory -> thread.channel.id == channel.id
    is Feed.Chat -> thread.key == conversation.key
    is Feed.Results -> false
}

private fun Conversation.parentFeed() = when (this) {
    is Conversation.Direct -> Feed.Directs
    is Conversation.Thread -> Feed.ChannelHistory(channel)
}

/** Private to one ordered batch. The previous window may still be on screen or
 * in the Back stack. Copy its references once, on the first effective change. */
private class MessageBatch(private val original: List<Message>) {
    private var changed: ArrayList<Message>? = null
    val rows: List<Message> get() = changed ?: original
    private fun edit(inserting: Boolean = false): ArrayList<Message> {
        changed?.let { return it }
        val copy = if (inserting) ArrayList<Message>(original.size + 1).also { it.addAll(original) } else ArrayList(original)
        changed = copy
        return copy
    }

    fun arrive(row: Message, prepend: Boolean = false) {
        val before = rows
        if (before.isEmpty() || row.id > before.last().id) edit(inserting = true).add(row)
        else if (prepend || row.id > before.first().id) {
            val index = before.binarySearchBy(row.id) { it.id }
            if (index < 0) edit(inserting = true).add(-index - 1, row)
        }
    }

    fun revise(update: MessageUpdate, oldest: Boolean, newest: Boolean, includes: (Conversation.Thread) -> Boolean,
               missing: ((Long, Conversation.Thread) -> Unit)? = null, insert: Boolean = true, boundary: Position? = null) {
        val move = (update as? MessageUpdate.Edit)?.move
        val ids = when (update) {
            is MessageUpdate.Delete -> update.ids
            is MessageUpdate.Edit -> move?.ids ?: setOf(update.id)
            else -> return metadata(update)
        }
        val destination = move?.destination
        val keep = destination == null || includes(destination)
        val first = (boundary as? Position.After)?.id ?: original.firstOrNull()?.id ?: Long.MAX_VALUE
        val last = (boundary as? Position.Before)?.id ?: original.lastOrNull()?.id ?: 0L
        for (id in ids) {
            val index = rows.binarySearchBy(id) { it.id }
            if (index >= 0) {
                val next = if (keep && update is MessageUpdate.Edit) update.applyTo(rows[index]) else null
                if (next == null) edit().removeAt(index) else if (next !== rows[index]) edit()[index] = next
            } else if (insert && destination != null && keep && (oldest || id >= first) && (newest || id <= last)) {
                val incoming = requireNotNull(move).rows[id]
                if (incoming != null) arrive(incoming, prepend = true) else missing?.invoke(id, destination)
            }
        }
    }

    fun metadata(update: MessageUpdate) {
        fun applyAt(index: Int) {
            if (index < 0) return
            val row = rows[index]
            val next = row.apply(update)
            if (next !== row) edit()[index] = next
        }
        when (update) {
            is MessageUpdate.New -> Unit
            is MessageUpdate.Edit, is MessageUpdate.Delete -> revise(update, false, false, { true }, insert = false)
            is MessageUpdate.React -> applyAt(rows.binarySearchBy(update.id) { it.id })
            is MessageUpdate.Flags -> {
                // A few IDs (e.g. the visible unread rows) rarely warrant scanning paged history.
                if (!update.all && (update.ids.size <= 1 || update.ids.size <= rows.size / 16)) {
                    for (id in update.ids) applyAt(rows.binarySearchBy(id) { it.id })
                } else for (index in rows.indices) applyAt(index)
            }
        }
    }
}

internal fun List<Message>.withMetadata(update: MessageUpdate) = MessageBatch(this).apply { metadata(update) }.rows

internal fun List<Message>.updated(feed: Feed, updates: List<MessageUpdate>, tail: Boolean, oldest: Boolean = false,
                                   home: Workspace? = null, boundary: Position? = null,
                                   missing: ((Long, Conversation.Thread) -> Unit)? = null): List<Message> {
    if (updates.isEmpty()) return this
    val batch = MessageBatch(this)
    for (update in updates) {
        if (update is MessageUpdate.New) {
            if (tail && (feed.includes(update.message) || home?.inHome(update.message.conversation) == true)) batch.arrive(update.message)
        } else if (feed is Feed.Results && home == null) {
            // The search endpoint determines membership. Update existing hits only.
            batch.metadata(update)
        } else batch.revise(update, oldest, tail, { home?.inHome(it) ?: feed.includes(it) }, missing,
            insert = feed != Feed.Recent, boundary = boundary)
    }
    return batch.rows
}

internal fun Workspace.inHome(chat: Conversation): Boolean? {
    if (chat is Conversation.Thread && subscriptions[chat.channel.id]?.channel?.name != chat.channel.name) return null
    return chat.visibility(policies, subscriptions) != TopicVisibility.Muted
}

internal fun Set<Change>.affectDestinations() = affectDirectory() || any { it is Change.TopicMoves || it is Change.MutedUsers }

/** One store per account. Keep latest windows and verified first-unread previews, never
 * search highlights, local drafts, credentials or authorization decisions. Valid for one live queue. */
internal class WorkspaceCache {
    private val pages = LinkedHashMap<String, Page>(16, .75f, true)
    private val prefetched = mutableSetOf<String>()
    // History already owns this longer list. Keep only its visit number as long
    // as all of its rows are current, never a second copy.
    private var pagedVisit: Long? = null
    private val topics = LinkedHashMap<Channel, List<Topic>>(16, .75f, true)
    private var topicRevision = 0L
    private val topicLookups = mutableMapOf<TopicActivity, Long>()
    val directory = ActivePeople { connected }
    var users: UserIndex? = null
    var groups: GroupDirectory? = null
    // Permission-only registration may omit people and inactive groups. Never use it for the group browser.
    var membership: GroupDirectory? = null
    var directoryVersion = 0L
        private set

    fun clearDirectories() {
        directoryVersion++
        directory.clear()
        users = null
        groups = null
        membership = null
    }
    // Only complete server reads belong here. Never retain an editor, selection,
    // confirmation, or a partial list assembled after a single write.
    val saved = mutableMapOf<CollectionKind, List<SavedText>>()
    val pending = mutableMapOf<ScheduleKind, List<Delivery>>()
    var uploads: UploadSnapshot? = null
    var queue: Any? = null
        private set
    private val connected get() = queue != null
    val recent: Page? get() = latest(Feed.Recent)
    fun message(id: Long): Message? = pages.values.firstNotNullOfOrNull { it.messages.messageById(id) }
    fun latest(feed: Feed): Page? = if (connected && feed !is Feed.Results) pages[key(feed)] else null

    /** Only for opening the latest window. Direct messages always belong to the user's own history. */
    fun forDisplay(feed: Feed, state: Workspace, previous: List<Message> = emptyList()): Page? {
        // A capped latest page may have shed the rows the reader scrolled to.
        latest(feed)?.let { return it.takeIf { page -> page.covers(previous) } }
        val thread = (feed as? Feed.Chat)?.conversation as? Conversation.Thread
        if (thread != null) return channelTopic(thread, state)?.takeIf { it.covers(previous) }
        if (feed != Feed.Directs && (feed !is Feed.Chat || feed.conversation !is Conversation.Direct)) return null
        val direct = if (feed is Feed.Chat) latest(Feed.Directs) else null
        val source = direct ?: recent ?: return null
        val page = source.subset(previous, feed::includes) ?: return null
        // Only a conversation-specific response may establish an empty DM for posting rules.
        if (page.messages.isEmpty() && feed is Feed.Chat || !page.fullWindow()) return null
        // A lagging Direct response must not hide a more recent DM already shown in Recent.
        if (direct != null) {
            val known = recent?.messages?.lastOrNull(feed::includes)
            if (known != null && page.messages.none { it.id == known.id }) return null
        }
        return page
    }

    /** A channel narrow sees the same shared history as channel + topic, including
     * messages from before joining. Recent alone can never establish that history. */
    private fun channelTopic(thread: Conversation.Thread, state: Workspace): Page? {
        val channel = thread.channel
        if (!channels || !state.mutesLoaded || thread.key in state.topicMoves ||
            state.subscriptions[channel.id]?.channel != channel || state.topicRules.canonical(thread.topic) != thread.topic) return null
        val source = latest(Feed.ChannelHistory(channel)) ?: return null
        val rows = source.messages.filter { row ->
            val chat = row.conversation as? Conversation.Thread ?: return null
            if (chat.channel.id != channel.id || chat.channel.name != channel.name || row.match != null) return null
            chat.key == thread.key
        }
        val page = source.copy(messages = rows)
        if (rows.isEmpty() || !page.fullWindow()) return null
        // A newer Recent or topic list may have arrived while the feed GET was in flight.
        val start = if (source.oldest) 0L else source.messages.first().id
        for (known in recent?.messages.orEmpty()) {
            if (known.id < start || known.conversation.key != thread.key) continue
            if (rows.messageById(known.id) != known) return null
        }
        if (topics[channel]?.any { it.lastMessageId > rows.last().id && it.name.equals(thread.topic, ignoreCase = true) } == true) return null
        return page
    }

    private fun Page.fullWindow() = oldest || messages.size >= historyPageSize

    // Both windows are ordered. Preserve older pages or newer server results on Back.
    private fun Page.covers(previous: List<Message>): Boolean {
        if (previous.isEmpty()) return true
        if (previous.size > messages.size) return false
        var covered = 0
        for (row in messages) {
            if (previous[covered].id != row.id) continue
            covered++
            if (covered == previous.size) return true
        }
        return false
    }

    private inline fun Page.subset(previous: List<Message>, include: (Message) -> Boolean): Page? {
        if (!covers(previous)) return null
        return copy(messages = messages.filter(include))
    }

    /** Only the built-in Inbox has an independent membership index. Require every
     * unread ID in its scope, even those before a conversation's last preview. */
    fun inboxMessages(state: Workspace): List<Message>? {
        val screen = state.screen as? Screen.Results ?: return null
        if (!screen.inbox || !indexedUnreads || !state.mutesLoaded || state.newer || state.jump != 0L) return null
        val index = state.unreads?.takeUnless { it.incomplete } ?: return null
        val window = recent?.messages ?: return null
        val all = state.inboxFilter.topics == RecentTopics.All
        fun included(chat: Conversation) = all || chat.visibility(state.policies, state.subscriptions) != TopicVisibility.Muted
        var expected = 0
        for (row in index.rows) {
            val chat = row.chat
            if (chat is Conversation.Thread && chat.channel.id !in state.subscriptions) return null
            if (!included(chat)) continue
            if (row.count !in 1..(window.size - expected)) return null
            expected += row.count
        }
        val matches = ArrayList<Message>(expected)
        for (message in window) {
            if (!message.unread || !included(message.conversation)) continue
            val row = index.byConversation[message.conversation.key] ?: return null
            if (row.count == 1) {
                if (message.id != row.first || message.id != row.last) return null
            } else if (row.revision == null || message.id !in row.revision) return null
            if (message.id <= (matches.lastOrNull()?.id ?: 0L)) return null
            matches.add(message)
        }
        return matches.takeIf { it.size == expected }
    }

    /** Keep muted DMs as raw pagination anchors. A missing or renamed channel
     * means we can't determine membership until subscriptions catch up. */
    private fun Workspace.inHome(message: Message) = inHome(message.conversation)

    private fun homePage(state: Workspace, landing: Landing?): Page? {
        val screen = state.screen
        if (screen !is Screen.Timeline || !screen.combined || !channels || !state.mutesLoaded ||
            state.newer || state.jump != 0L || landing?.position(screen) != Position.Latest) return null
        val exact = pages[combinedKey]
        // Back from a conversation targets a row in the previous timeline. Require
        // the entire window, including that row, in the same live server narrow.
        if (exact != null && exact.covers(state.messages) &&
            (state.feedAnchor == null || state.messages.any { it.id == state.feedAnchor })) return exact
        if (state.feedAnchor != null) return null
        return recent?.subset(state.messages) { state.inHome(it) ?: return null }
    }

    fun invalidateCombined() {
        pages.remove(combinedKey)
    }

    /** Only the built-in latest timeline can populate this entry. Its membership
     * depends on mutes, independently of the unfiltered Recent window. */
    fun rememberCombined(state: Workspace, page: Page, started: Long) {
        if (revision != started || !channels || !state.mutesLoaded || state.screen != Screen.Timeline() ||
            !page.newest || !page.fullWindow() || page.messages.any { state.inHome(it) != true }) return
        // A lagging GET must not replace messages we already know belong here.
        val start = if (page.oldest) 0L else page.messages.first().id
        val known = recent?.messages?.filter { it.id >= start && (state.inHome(it) ?: return) }
        if (known != null && !page.covers(known)) return
        rememberPage(combinedKey, page)
    }

    fun combined(state: Workspace, landing: Landing?): Workspace? {
        val page = homePage(state, landing) ?: return null
        if (!page.fullWindow()) return null
        return state.copy(messages = page.messages, more = !page.oldest, historyLimited = page.historyLimited,
            loading = false, problem = null)
    }

    /** A server result needs as much preceding context as an Around request or
     * the start of available history. The chat page already reaches the live tail. */
    fun around(selected: Message, state: Workspace): Page? {
        if (!state.mutesLoaded || selected.sender.id in state.mutedUsers || selected.conversation.mutedDirect(state.mutedUsers) ||
            selected.conversation.key in state.topicMoves) return null
        val page = latest(Feed.Chat(selected.conversation))
            ?: channelTopic(selected.conversation as? Conversation.Thread ?: return null, state) ?: return null
        return page.contextFor(selected, historyPageSize / 2)
    }

    /** Only an exact conversation establishes continuity. Compare original HTML
     * and keep any search highlights confined to the results list. */
    fun context(selected: Message): Page? = latest(Feed.Chat(selected.conversation))?.contextFor(selected, 0)

    private fun Page.contextFor(selected: Message, before: Int): Page? {
        if (selected.collapsed || selected.id <= 0) return null
        val index = messages.binarySearchBy(selected.id) { it.id }
        if (index < 0 || !oldest && index < before) return null
        val row = messages[index]
        return takeIf { !row.collapsed && row.conversation.key == selected.conversation.key && row.match == null &&
            row.sender == selected.sender && row.html == selected.html && row.widget == selected.widget &&
            row.previewsHidden == selected.previewsHidden && row.action == selected.action }
    }

    /** Only an exact conversation window can satisfy a previous-page request. */
    fun before(chat: Conversation, anchor: Long, limit: Int): Page? {
        if (!connected) return null
        val page = pages[chat.key] ?: return null
        val earlier = page.messages.takeWhile { it.id < anchor }
        if (earlier.size < limit && !page.oldest) return null
        val oldest = page.oldest && earlier.size <= limit
        return Page(earlier.takeLast(limit), oldest, newest = false, historyLimited = oldest && page.historyLimited)
    }

    /** A page either touches the current boundary or cannot prove there is no gap. */
    fun adjacent(feed: Feed, position: Position, limit: Int): Page? {
        if (position !is Position.Before && position !is Position.After) return null
        val page = latest(feed) ?: return null
        val id = if (position is Position.Before) position.id else (position as Position.After).id
        val index = page.messages.binarySearchBy(id) { it.id }
        if (index < 0) return null
        if (position is Position.Before) {
            if (index == 0 || index < limit && !page.oldest) return null
            val oldest = index <= limit && page.oldest
            return Page(page.messages.subList((index - limit).coerceAtLeast(0), index), oldest, newest = false,
                historyLimited = oldest && page.historyLimited)
        }
        if (index == page.messages.lastIndex) return null
        val end = (index + 1 + limit).coerceAtMost(page.messages.size)
        return Page(page.messages.subList(index + 1, end), oldest = false, newest = end == page.messages.size)
    }
    var channels = false
        private set
    private var unreadSnapshot = false
    val indexedUnreads get() = channels && unreadSnapshot
    // Increment only when a pending page cannot be reconciled by replaying its updates.
    var revision = 0L
        private set

    private fun key(feed: Feed): String = when (feed) {
        Feed.Recent -> "recent"
        Feed.Directs -> "directs"
        is Feed.Chat -> feed.conversation.key
        is Feed.ChannelHistory -> "channel:${feed.channel.id}"
        is Feed.Results -> error("Search membership belongs to the server")
    }

    fun clear(registered: Boolean = false) {
        queue = if (registered) Any() else null
        channels = false
        clearDirectories()
        saved.clear()
        pending.clear()
        uploads = null
        invalidateMessages()
    }

    fun invalidateMessages() {
        revision++
        pagedVisit = null
        unreadSnapshot = false
        pages.clear()
        prefetched.clear()
        topics.clear()
    }

    fun invalidateConversation(chat: Conversation) {
        revision++
        pagedVisit = null
        invalidateCombined()
        pages.remove(key(Feed.Recent))
        pages.remove(chat.key)
        prefetched.remove(chat.key)
        pages.remove(unreadKey(chat))
        prefetched.remove(unreadKey(chat))
        if (chat is Conversation.Thread) {
            pages.remove(key(Feed.ChannelHistory(chat.channel)))
            topics.keys.removeAll { it.id == chat.channel.id }
        } else pages.remove(key(Feed.Directs))
    }

    fun invalidate(changes: Set<Change>) {
        if (Change.Disconnected in changes || Change.AccessDenied in changes) return clear()
        if (Change.Registered in changes) clear(registered = true)
        else if (changes.affectDirectory() || changes.any { it is Change.Retention || it is Change.Linkifiers || it is Change.MutedUsers }) {
            invalidateMessages()
            if (changes.affectDirectory()) clearDirectories()
            channels = false
        }
        if (changes.any { it is Change.Subscriptions }) channels = connected
        val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items
        if (updates == null && (changes.any { it is Change.TopicMoves } ||
            Change.History in changes || Change.NewMessage in changes)) invalidateMessages()
        if (updates?.changesTopics() == true) {
            // Removing the highest ID doesn't tell us the next highest. Refresh only topic metadata.
            topics.clear()
            topicRevision++
        }
        // A count from before a missed event may remain visible, but cannot select an anchor.
        if (changes.any { it is Change.ReadFlags } || updates.orEmpty().any {
                it is MessageUpdate.Edit || it is MessageUpdate.Delete || it is MessageUpdate.New && it.message.unread ||
                    it is MessageUpdate.Flags && it.flag == MessageUpdate.Flag.Read
            }) unreadSnapshot = false
        changes.filterIsInstance<Change.Unreads>().singleOrNull()?.let { unreadSnapshot = connected && !it.incomplete }
    }

    /** Show matching messages immediately while the first exact page loads. Parent
     * feeds cannot prove the conversation's pagination or that it is empty. */
    fun preview(state: Workspace, landing: Landing?): List<Message> {
        if (!connected || state.newer || state.jump != 0L || state.feedAnchor != null) return emptyList()
        val screen = state.screen
        val feed = state.feed ?: return emptyList()
        when (screen) {
            is Screen.Thread -> {
                if (landing != Landing.Newest || screen.target != null || screen.firstUnread) return emptyList()
            }
            is Screen.Timeline -> {
                if (screen.direct) return emptyList()
                if (screen.combined) return homePage(state, landing)?.messages.orEmpty()
                if (landing?.position(screen) != Position.Latest) return emptyList()
            }
            is Screen.Home -> {
                if (screen.tab != Tab.Direct) return emptyList()
            }
            else -> return emptyList()
        }
        return preview(feed)
    }

    fun preview(feed: Feed): List<Message> {
        if (!connected) return emptyList()
        val parent = (feed as? Feed.Chat)?.conversation?.parentFeed()
        val recent = pages[key(Feed.Recent)]?.messages.orEmpty().filter(feed::includes)
        val specific = parent?.let { pages[key(it)] }?.messages.orEmpty().filter(feed::includes)
        if (specific.isEmpty()) return recent
        if (recent.isEmpty()) return specific
        return (specific + recent).distinctBy { it.id }.sortedBy { it.id }.takeLast(windowLimit)
    }

    fun restore(state: Workspace, landing: Landing?, previousVisit: Long? = null): Workspace? {
        if (!connected) return null
        val screen = state.screen
        if (screen is Screen.Timeline && screen.direct) return null
        if (screen is Screen.Timeline && screen.combined) return combined(state, landing)
        val restored = when (screen) {
            Screen.Directory -> {
                val list = directory.cached ?: return null
                state.copy(people = list, recipients = state.recipients?.map { person -> list.find { it.id == person.id } ?: person })
            }
            is Screen.Topics -> state.copy(topics = topics[screen.channel] ?: return null)
            Screen.Home(Tab.Channels) -> if (channels) state else return null
            else -> {
                val feed = state.feed?.takeUnless { it is Feed.Results } ?: return null
                if (screen is Screen.Thread && (screen.target != null || screen.firstUnread) || state.newer || state.jump != 0L) return null
                if ((screen is Screen.Thread || screen is Screen.Timeline) && landing?.position(screen) != Position.Latest) return null
                if (previousVisit != null && previousVisit == pagedVisit && screen is Screen.Home &&
                    state.messages.size > windowLimit && latest(feed) != null) {
                    pagedVisit = state.visit
                    return state.copy(loading = false, problem = null)
                }
                val page = forDisplay(feed, state, state.messages) ?: return null
                if (feed is Feed.Chat) prefetched.remove(feed.conversation.key)
                state.copy(messages = page.messages, more = !page.oldest, historyLimited = page.historyLimited, newer = false,
                    verifiedEmptyDirect = screen is Screen.Thread && screen.chat is Conversation.Direct && page.provesEmpty())
            }
        }
        return restored.copy(loading = false, problem = null)
    }

    fun remember(state: Workspace, started: Long) {
        if (!connected || revision != started) return
        when (val screen = state.screen) {
            is Screen.Topics -> {
                topics[screen.channel] = state.topics
                trimTopics()
            }
            Screen.Home(Tab.Channels) -> channels = true
            else -> {
                val feed = state.feed ?: return
                if (screen is Screen.Thread && screen.chat is Conversation.Direct && state.messages.isEmpty() && !state.verifiedEmptyDirect) return
                if (feed is Feed.Results || state.newer || state.jump != 0L || state.messages.size > windowLimit && state.feedAnchor != null) return
                rememberLatest(feed, Page(state.messages, !state.more, historyLimited = state.historyLimited), started)
                if (screen is Screen.Home && state.messages.size > windowLimit) pagedVisit = state.visit
            }
        }
    }

    fun rememberLatest(feed: Feed, page: Page, started: Long) {
        if (!connected || revision != started || feed is Feed.Results || !page.newest) return
        if (feed is Feed.Chat && feed.conversation is Conversation.Direct && page.messages.isEmpty() && !page.provesEmpty()) return
        if (feed == Feed.Recent) invalidateCombined()
        if (feed == Feed.Recent || feed == Feed.Directs) pagedVisit = null
        rememberPage(key(feed), page)
    }

    fun rememberPreview(chat: Conversation, page: Page, started: Long) {
        if (!connected || revision != started || !page.newest || page.messages.isEmpty() || pages.containsKey(chat.key)) return
        prefetched.add(chat.key)
        rememberPage(chat.key, page, speculative = true)
    }

    // An unread window may end well before the latest message. Give it its own
    // key within the same speculative budget, never a place in latest().
    private fun unreadKey(chat: Conversation) = "unread:${chat.key}"

    fun unreadAnchor(chat: Conversation, state: Workspace): Long? {
        if (!indexedUnreads || !state.mutesLoaded || chat.key in state.topicMoves || chat.mutedDirect(state.mutedUsers) ||
            chat.visibility(state.policies, state.subscriptions) == TopicVisibility.Muted) return null
        if (chat is Conversation.Thread && state.subscriptions[chat.channel.id]?.channel != chat.channel) return null
        return state.unreads?.takeUnless { it.incomplete }?.byConversation?.get(chat.key)?.first?.takeIf { it > 0 }
    }

    fun unreadPreview(chat: Conversation, state: Workspace): Page? {
        val first = unreadAnchor(chat, state) ?: return null
        val page = pages[unreadKey(chat)] ?: return null
        return page.takeIf { it.anchor == first && it.messages.firstOrNull { row -> row.unread }?.id == first }
    }

    fun rememberUnread(chat: Conversation, page: Page, state: Workspace, started: Long) {
        val first = unreadAnchor(chat, state) ?: return
        if (revision != started || page.anchor != first || page.messages.size > windowLimit ||
            page.messages.firstOrNull { it.unread }?.id != first || page.messages.any { it.conversation.key != chat.key }) return
        val id = unreadKey(chat)
        prefetched.add(id)
        pages[id] = page
        trim()
    }

    /** A complete live window can supply the context, but only Zulip can choose the anchor. */
    fun unreadContext(feed: Feed.Chat, state: Workspace): Page? {
        val first = unreadAnchor(feed.conversation, state) ?: return null
        val page = forDisplay(feed, state) ?: return null
        val index = page.messages.indexOfFirst { it.unread }
        if (index < 0 || page.messages[index].id != first || !page.oldest && index < historyPageSize / 2) return null
        return page.copy(anchor = first)
    }

    val roomForPreview get() = prefetched.isNotEmpty() || pages.size < maxWindows &&
        pages.values.sumOf { it.messages.size } <= maxRows - historyPageSize

    private fun rememberPage(id: String, page: Page, speculative: Boolean = false) {
        if (!speculative) prefetched.remove(id)
        // Opening an anchor near the live end often returns only half a page.
        // Retain already downloaded history only across an identical suffix.
        if (!page.oldest && page.messages.isNotEmpty() && page.messages.size < windowLimit && id != combinedKey) {
            val known = pages[id]?.messages
            if (known != null && known.size > page.messages.size &&
                known.subList(known.size - page.messages.size, known.size) == page.messages) return
        }
        val rows = page.messages.takeLast(windowLimit)
        val oldest = page.oldest && rows.size == page.messages.size
        pages[id] = Page(rows, oldest, historyLimited = oldest && page.historyLimited)
        trim()
    }

    private fun trim() {
        while (pages.size > maxWindows || pages.values.sumOf { it.messages.size } > maxRows ||
            pages.values.sumOf { page -> page.messages.sumOf { it.html.length.toLong() } } > 2_000_000L) {
            // Browsing a long list must not evict an opened chat or the list itself.
            val id = pages.keys.firstOrNull { it in prefetched } ?: pages.keys.first()
            pages.remove(id)
            prefetched.remove(id)
        }
    }

    private fun trimTopics() {
        while (topics.size > 12 || topics.values.sumOf { it.size } > 10000) topics.remove(topics.keys.first())
    }

    fun cachedTopics(channel: Channel): List<Topic>? = topics[channel]

    fun accept(change: ContentChange) {
        pages.replaceAll { _, page ->
            val rows = page.messages.replacing(change.id, change::apply)
            if (rows === page.messages) page else page.copy(messages = rows)
        }
        pages.entries.removeAll { (id, page) ->
            val invalid = page.messages.isEmpty() && (!page.oldest || !page.newest || id.startsWith("dm:")) ||
                page.anchor != null && page.messages.messageById(page.anchor) == null
            if (invalid) prefetched.remove(id)
            invalid
        }
        trim()
    }

    /** For choosing a destination or completing a name. Permission checks use the server directly. */
    suspend fun lookupTopics(channel: Channel, client: ChatClient, retry: Boolean = true): List<Topic> {
        cachedTopics(channel)?.let { return it }
        val started = revision
        val topicStart = topicRevision
        val activity = TopicActivity()
        topicLookups[activity] = channel.id
        try {
            val rows = client.topics(channel)
            currentCoroutineContext().ensureActive()
            if (started != revision || topicStart != topicRevision) {
                if (!connected) throw ChatFailure(Problem.Network)
                if (!retry) throw ChatFailure(Problem.Server)
                return lookupTopics(channel, client, retry = false)
            }
            val merged = activity.merge(rows)
            if (connected) {
                topics[channel] = merged
                trimTopics()
            }
            return merged
        } finally {
            topicLookups.remove(activity)
        }
    }

    fun updateTopics(activity: Map<Long, TopicActivity>, visible: Channel?): List<Topic>? {
        for ((pending, channel) in topicLookups) activity[channel]?.let(pending::record)
        if (topics.isEmpty() || activity.isEmpty()) return null
        topics.replaceAll { channel, rows -> activity[channel.id]?.merge(rows) ?: rows }
        trimTopics()
        return visible?.takeIf { it.id in activity }?.let(topics::get)
    }

    fun update(updates: List<MessageUpdate>, state: Workspace? = null, updatePaged: ((Long) -> Boolean)? = null) {
        if (!connected || updates.isEmpty()) return
        // Flags and reactions don't grow the retained window. New arrivals can
        // change its boundaries and need reconciliation when the reader returns.
        pagedVisit?.let { visit ->
            if (updates.any { it is MessageUpdate.New } || updatePaged?.invoke(visit) != true) pagedVisit = null
        }
        if (pages.isEmpty()) return
        if (updates.hasRevisions()) {
            val invalid = mutableSetOf<String>()
            pages.replaceAll { id, page ->
                val batch = MessageBatch(page.messages)
                fun includes(chat: Conversation): Boolean = when (id) {
                    combinedKey -> state?.inHome(chat) ?: run { invalid.add(id); false }
                    else -> id == key(Feed.Recent) || id == key(chat.parentFeed()) || id == chat.key || id == unreadKey(chat)
                }
                for (update in updates) {
                    if (update is MessageUpdate.Edit && update.move != null && update.move.destination == null &&
                        (id == combinedKey || id == key(Feed.Recent) || id == "channel:${update.move.toChannel}" ||
                            id.removePrefix("unread:") == topicKey(update.move.toChannel, update.move.topic))) invalid.add(id)
                    if (update is MessageUpdate.New) {
                        if (page.newest && includes(update.message.conversation)) batch.arrive(update.message)
                    } else batch.revise(update, page.oldest, page.newest, ::includes,
                        missing = { _, _ -> invalid.add(id) }, insert = id != key(Feed.Recent))
                }
                val rows = batch.rows
                if (rows.isEmpty() && (!page.oldest || !page.newest || id.startsWith("dm:") && page.messages.isNotEmpty()) ||
                    page.anchor != null && rows.messageById(page.anchor) == null)
                    invalid.add(id)
                when {
                    rows === page.messages -> page
                    rows.size > windowLimit -> page.copy(messages = rows.takeLast(windowLimit), oldest = false, historyLimited = false)
                    else -> page.copy(messages = rows)
                }
            }
            invalid.forEach { pages.remove(it); prefetched.remove(it) }
            trim()
            return
        }
        if (updates.none { it is MessageUpdate.New }) {
            pages.replaceAll { _, page ->
                val rows = page.messages.updated(Feed.Recent, updates, tail = false)
                if (rows === page.messages) page else page.copy(messages = rows)
            }
            return
        }
        val batches = mutableMapOf<String, MessageBatch>()
        for (update in updates) {
            if (update is MessageUpdate.New) {
                val row = update.message
                val chat = row.conversation
                val targets = mutableListOf(key(Feed.Recent), key(chat.parentFeed()), chat.key)
                val unread = unreadKey(chat)
                if (pages[unread]?.newest == true) targets.add(unread)
                if (pages.containsKey(combinedKey)) when (state?.inHome(row)) {
                    true -> targets.add(combinedKey)
                    false -> Unit
                    null -> invalidateCombined()
                }
                for (id in targets) {
                    val page = pages[id] ?: continue
                    batches.getOrPut(id) { MessageBatch(page.messages) }.arrive(row)
                }
            } else for ((id, page) in pages) {
                batches.getOrPut(id) { MessageBatch(page.messages) }.metadata(update)
            }
        }
        // Only publish windows that survived membership checks. Retain the newest
        // rows once, after flags and reactions have reached the right arrivals.
        var grew = false
        pages.replaceAll { id, page ->
            val rows = batches[id]?.rows ?: return@replaceAll page
            if (rows.size > page.messages.size) grew = true
            when {
                rows === page.messages -> page
                rows.size > windowLimit -> Page(rows.takeLast(windowLimit), oldest = false)
                else -> page.copy(messages = rows)
            }
        }
        if (grew) trim()
    }
}
