package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Tab { Recent, Channels, Direct }

/** A scroll position without messages or UI objects. */
data class BrowserPosition(val index: Int, val offset: Int, val conversation: String? = null) {
    fun indexIn(rows: List<RecentRow>): Int {
        return indexIn(rows) { it.latest.conversation.key }
    }

    fun <T> indexIn(rows: List<T>, key: (T) -> String): Int {
        if (conversation == null || rows.getOrNull(index)?.let(key) == conversation) return index
        return rows.indexOfFirst { key(it) == conversation }.takeIf { it >= 0 } ?: index
    }
}

private val allUnread = Feed.Results(Search("is:unread"))
private val combinedFeed = Feed.Results(Search("in:home"))
internal const val historyPageSize = 75

sealed interface Screen {
    data class Home(val tab: Tab) : Screen
    data class Topics(val channel: Channel) : Screen
    data class Timeline(val channel: Channel? = null, val direct: Boolean = false) : Screen {
        init { require(channel == null || !direct) }
        val combined get() = channel == null && !direct
    }
    data object Directory : Screen
    data class Thread(val chat: Conversation, val target: Long? = null, val firstUnread: Boolean = false) : Screen
    data class Results(val query: Search, val inbox: Boolean = false, val sharedAudience: Set<Long>? = null) : Screen
}

data class Workspace(
    val screen: Screen = Screen.Home(Tab.Recent),
    val messages: List<Message> = emptyList(),
    val unreads: Change.Unreads? = null,
    val starCount: Int? = null,
    val inboxPeople: Map<Long, Person> = emptyMap(),
    val inboxFilter: InboxFilter = InboxFilter(),
    val channelFilter: ChannelFilter = ChannelFilter(),
    val subscriptions: Map<Long, Subscription> = emptyMap(),
    val topics: List<Topic> = emptyList(),
    val topicFilter: TopicFilter = TopicFilter(),
    val recentFilter: RecentFilter = RecentFilter(),
    val directFilter: String = "",
    val topicRules: TopicRules = TopicRules(),
    val people: List<Person> = emptyList(),
    val mutedUsers: Set<Long> = emptySet(),
    val mutesLoaded: Boolean = false,
    val canHideLinkPreviews: Boolean = false,
    val previews: Change.Previews = Change.Previews(),
    val uploadLimitMiB: Int? = null,
    val messageRules: MessagePolicy = MessagePolicy(),
    val posting: PostingIssue? = null,
    val verifiedExistingTopic: Boolean = false,
    val verifiedEmptyDirect: Boolean = false,
    val permissionVersion: Long = 0,
    val recipients: List<Person>? = null,
    val more: Boolean = false,
    val historyLimited: Boolean = false,
    val newer: Boolean = false,
    val loading: Boolean = true,
    val draft: String = "",
    val browsingDrafts: Boolean = false,
    val sending: Boolean = false,
    val outgoing: List<Outgoing> = emptyList(),
    val sendProblem: Problem? = null,
    val sentId: Long? = null,
    val feedAnchor: Long? = null,
    val feedOffset: Int? = null,
    val pausedForLink: Boolean = false,
    val returnReminder: Long? = null,
    val returnUploads: UploadView? = null,
    // A new visit can have the same route, e.g. sharing to the conversation being searched.
    val visit: Long = 0,
    val browserPosition: BrowserPosition? = null,
    val jump: Long = 0,
    val inspection: Inspection? = null,
    val reactionPicker: ReactionPicker? = null,
    val moving: MoveEditor? = null,
    // The destination key blocks sends and scheduled or synced drafts in either kind of chat.
    val deletingTopic: String? = null,
    val topicMoves: Map<String, TopicMove> = emptyMap(),
    val moveReview: MoveReview? = null,
    val topicSettings: TopicSettings = TopicSettings(),
    val topicBrowser: TopicBrowser? = null,
    val linkedDialog: LinkedDialog? = null,
    val topicFailure: Problem? = null,
    val markingRange: Boolean = false,
    val changing: Long? = null,
    val updating: Set<Long> = emptySet(),
    val starring: Boolean = false,
    val problem: Problem? = null,
    val reactivatedChannels: Set<Long> = emptySet(),
    val subscriptionsStale: Boolean = false,
) {
    val policies get() = topicSettings.policies
    internal fun withChannelPrivacy(): Workspace {
        val rows = messages.withChannelPrivacy(subscriptions)
        val source = screen.channelContext
        val channel = source?.withPrivacy(subscriptions)
        val destination = if (channel == null || channel === source) screen else when (screen) {
            is Screen.Thread -> screen.copy(chat = (screen.chat as Conversation.Thread).copy(channel = channel))
            is Screen.Topics -> screen.copy(channel = channel)
            is Screen.Timeline -> screen.copy(channel = channel)
            else -> screen
        }
        return if (rows === messages && destination === screen) this else copy(messages = rows, screen = destination)
    }
    val orderedSubscriptions get() = subscriptions.values.sortedWith(compareByDescending<Subscription> { it.options.pinned }
        .thenBy { it.options.muted }.thenBy { it.channel.name.lowercase() })
    val channels get() = orderedSubscriptions.map { it.channel }
    val groupReady get() = !loading && recipients != null && recipients.size >= 2 && recipients.all { it in people && it.id !in mutedUsers }

    val feed: Feed? get() = when (screen) {
        is Screen.Home -> when (screen.tab) {
            Tab.Recent -> Feed.Recent
            Tab.Direct -> Feed.Directs
            Tab.Channels -> null
        }
        is Screen.Thread -> Feed.Chat(screen.chat)
        is Screen.Timeline -> if (screen.direct) Feed.Directs else screen.channel?.let(Feed::ChannelHistory) ?: combinedFeed
        is Screen.Results -> if (screen.inbox && inboxFilter.topics == RecentTopics.All) allUnread else Feed.Results(screen.query)
        else -> null
    }

    /** A deliberately opened channel shows even a muted channel, but skips its muted topics.
     * Keep the unfiltered page for pagination and for live visibility changes. */
    private fun inTimeline(chat: Conversation, timeline: Screen.Timeline): Boolean = when {
        timeline.direct -> chat is Conversation.Direct && !chat.mutedDirect(mutedUsers)
        timeline.channel != null -> chat is Conversation.Thread && chat.channel.id == timeline.channel.id && policies[chat.key] != TopicVisibility.Muted
        else -> !chat.mutedDirect(mutedUsers) && chat.visibility(policies, subscriptions) != TopicVisibility.Muted
    }

    fun transcriptMessages(): List<Message> = when (screen) {
        is Screen.Results -> browsableMessages()
        is Screen.Timeline -> messages.filter { inTimeline(it.conversation, screen) }
        else -> messages
    }

    internal fun transcriptMessage(id: Long): Message? = messages.messageById(id)?.takeIf {
        when (screen) {
            is Screen.Results -> !hideMutedDirects() || !it.conversation.mutedDirect(mutedUsers)
            is Screen.Timeline -> inTimeline(it.conversation, screen)
            else -> true
        }
    }
}

sealed interface Action {
    data class Select(val tab: Tab) : Action
    data class SelectChannel(val channel: Channel) : Action
    data class OpenChannel(val channel: Channel) : Action
    data class FilterTopics(val filter: TopicFilter) : Action
    data class FilterRecent(val filter: RecentFilter) : Action
    data class FilterDirect(val query: String) : Action
    data class FilterChannels(val filter: ChannelFilter) : Action
    data class OpenMatch(val visit: Long, val match: LocalMatch) : Action
    data class FilterInbox(val filter: InboxFilter) : Action
    data class OpenFeed(val channel: Channel) : Action
    data object DirectFeed : Action
    data class ToggleChannelFeed(val channel: Channel) : Action
    data class Open(val chat: Conversation, val target: Long? = null) : Action
    data class OpenUnread(val key: String) : Action
    data class NextUnread(val kind: UnreadKind) : Action
    data class Find(val text: String, val scope: Conversation? = null) : Action
    data class ViewProfile(val person: Person) : Action
    data class ReplyMention(val person: Person) : Action
    data object NewDirect : Action
    data object NewGroup : Action
    data class MessageGroup(val id: Long) : Action
    data class ToggleRecipient(val person: Person) : Action
    data object OpenGroup : Action
    data object Back : Action
    data object Refresh : Action
    data object Older : Action
    data object Newer : Action
    data object Latest : Action
    data class JumpBoundary(val oldest: Boolean) : Action
    data object FirstUnread : Action
    data class JumpToDate(val at: Long) : Action
    data class Edit(val text: String) : Action
    data class Typing(val editing: Long? = null) : Action
    data object Send : Action
    data object DismissSendProblem : Action
    data class Seen(val ids: List<Long>) : Action
    data class ResumeReading(val visit: Long) : Action
    data class Read(val id: Long) : Action
    data class MarkRange(val read: Boolean) : Action
    data class MarkUnreadFrom(val review: UnreadFrom) : Action
    data class ReadCounter(val review: CounterRead) : Action
    data class ReadAtEnd(val review: CounterRead) : Action
    data class MarkListedUnread(val review: ListedUnread) : Action
    data class ReadTopics(val scope: TopicRead, val visit: Long) : Action
    data class Unstar(val review: StarReview) : Action
    data class Inspect(val id: Long, val detail: Detail, val item: String? = null) : Action
    data class QuoteSelection(val view: Inspection, val start: Int, val end: Int, val forward: Boolean = false) : Action
    class QuoteRendered(val message: Message, val text: String, val forward: Boolean) : Action
    data class SelectMessages(val id: Long, val forward: Boolean = false) : Action
    data object CloseInspection : Action
    data class PickReactions(val id: Long) : Action
    data class ToggleReaction(val target: ReactionTarget, val emoji: Emoji) : Action
    data class CloseReactions(val target: ReactionTarget) : Action
    data class ChangeMessage(val id: Long, val change: MessageChange) : Action
    data class ClearContent(val review: Inspection) : Action
    data class Remind(val id: Long) : Action
    data class MoveMessage(val source: MessageMove) : Action
    data class MoveTopic(val review: TopicDeletion) : Action
    data class EditMove(val move: Move) : Action
    data object CancelMove : Action
    data object ConfirmMove : Action
    data class AcceptMove(val impact: MoveImpact) : Action
    data object ReviseMove : Action
    data class ReviewRecentMove(val editor: MoveEditor) : Action
    data class ReviewMove(val move: TopicMove) : Action
    data class FollowMove(val review: MoveReview, val transfer: Boolean) : Action
    data class StayHere(val move: TopicMove) : Action
    data object CloseMoveReview : Action
    data object ToggleResolved : Action
    data class BrowseTopics(val browser: TopicBrowser?) : Action
    data class ToggleTopicMute(val chat: Conversation.Thread) : Action
    data class SetVisibility(val value: TopicVisibility, val target: Conversation.Thread? = null, val before: ConfiguredTopic? = null) : Action
    data class DeleteTopic(val review: TopicDeletion) : Action
    data class DeleteChat(val review: ChatDeletion) : Action
    data object SendLater : Action
    data object DismissError : Action
}

/** Serialized on the UI dispatcher. Each workspace owns its requests and unsent drafts. */
class WorkspaceStore(val client: ChatClient, private val scope: CoroutineScope, val reading: DeviceReading = DeviceReading(scope),
                     storage: DraftStorage? = null, offlineStorage: OfflineStorage? = null, keyStorage: KeyStorage? = null,
                     writerStorage: WriterStorage? = null, feedStorage: FeedStorage? = null, zoneStorage: ZoneDismissalStorage? = null,
                     pinStorage: ViewPinStorage? = null, private val clearAlerts: (AlertRemoval) -> Unit = {}) {
    val writer = writerStorage?.let { MessageWriter(scope, it) }
    private var inserting: WritingRequest? = null

    private fun reviewing(request: WritingRequest, visit: Long): Boolean {
        val writing = writer?.state?.value ?: return false
        val chat = (current.screen as? Screen.Thread)?.chat ?: return false
        return scope.isActive && writing.origin != null && writing.request === request && request.result != null &&
            inserting !== request && !writing.saving && current.visit == visit && chat.key == request.destination &&
            current.inspection == null && !current.sending && canReply(chat)
    }

    /** Stage only this answer's selected files. Upload and text insertion are separate decisions. */
    fun attachWriterFiles(request: WritingRequest, visit: Long, files: List<WritingFile>): Boolean {
        if (!reviewing(request, visit) || composer.inUse || !canAttachUpload(null) || current.uploadLimitMiB == 0 ||
            files.isEmpty() || files.size > request.outputs.size) return false
        val selected = files.toList()
        if (selected.distinct().size != selected.size || selected.any { it !in request.outputs }) return false
        composer.selectFiles(selected.size, reviewSingle = true) { selected[it].upload() }
        return true
    }

    fun insertAnswer(request: WritingRequest, visit: Long): Boolean {
        val writer = writer ?: return false
        val answer = request.result ?: return false
        if (answer.isBlank() || !reviewing(request, visit)) return false
        inserting = request
        val draft = current.draft
        dispatch(Action.Edit(if (draft.isEmpty()) answer else "$draft\n\n$answer"))
        scope.launch {
            flushDrafts()
            if (!draftSaveFailed.value) writer.discard(request)
            inserting = null
        }
        return true
    }
    private val drafts = LocalDrafts(scope, storage)
    private val outbox = Outbox(drafts)
    private val mutable = MutableStateFlow(Workspace(topicMoves = drafts.routes))
    val state = mutable.asStateFlow()
    private val offline = MutableStateFlow(false)
    val disconnected = offline.asStateFlow()
    private val cache = WorkspaceCache()
    private val liveQueue get() = cache.queue?.takeIf { (client as? EchoClient)?.echoQueue != null }
    val offlineHistory = OfflineHistory(client, scope, offlineStorage, cache)
    val offlineReplies = OfflineReplies(drafts, { offlineHistory.state.value.copy })
    private val pending = PendingChanges()
    private var current = mutable.value
        set(value) {
            if (value.topicSettings !== field.topicSettings || value.subscriptions !== field.subscriptions) cache.invalidateCombined()
            // A subscription snapshot can arrive after history. Never rescan pages on a flag or draft change.
            field = if (value.subscriptions !== field.subscriptions || value.visit != field.visit) value.withChannelPrivacy() else value
            if (field.reactionPicker?.target?.available(field) == false) field = field.copy(reactionPicker = null)
            publish()
        }
    private fun publish() {
        val visible = outbox.display(pending.display(current))
        mutable.value = if (subscriptionsStale) visible.copy(subscriptionsStale = true) else visible
        conversationSearch.sync()
        lookup.checkMedia()
    }
    private val history = ArrayDeque<Workspace>()

    // Not UI state: scrolling must not recompose the workspace. A null anchor
    // means the reader is following the live end of the conversation.
    private var readingMessage: Long? = null
    private var visibleMessage: Long? = null
    private var visibleOffset = 0
    private var listPosition: BrowserPosition? = null
    private val bookmarks = feedStorage?.let { FeedBookmarks(it, scope) }
    private var pendingPlace = feedStorage?.initial
    private var restartingFeed: Job? = null
    private var restartChanges: PageChanges? = null
    private var canBookmark = false
    fun rememberReadingMessage(visit: Long, id: Long?, offset: Int = 0, following: Boolean = false) {
        if (visit != current.visit) return
        readingMessage = id.takeUnless { following }
        visibleMessage = id
        visibleOffset = offset
        rememberPlace()
    }

    fun rememberPlace(immediate: Boolean = false) {
        if (launching.value != null || pendingPlace != null) return
        if (bookmarks != null && canBookmark && current.screen != Screen.Directory && current.problem == null && !awaitingHome) {
            val id = visibleMessage ?: current.feedAnchor ?: (current.screen as? Screen.Thread)?.target ?: current.messages.lastOrNull()?.id
            if (!current.loading || current.messages.isNotEmpty()) {
                bookmarks.remember(current.feedPlace(id, visibleOffset, listPosition), immediate)
            }
        }
        if (!offlineHistory.state.value.enabled) return
        val place = when (val screen = current.screen) {
            is Screen.Home -> ReadingPlace(screen.tab)
            is Screen.Topics -> ReadingPlace(Tab.Channels, screen.channel.id)
            is Screen.Thread -> {
                val message = readingMessage ?: current.messages.lastOrNull()?.id ?: return
                if (current.messages.messageById(message)?.conversation?.key != screen.chat.key) return
                val channel = (screen.chat as? Conversation.Thread)?.channel?.id
                ReadingPlace(if (channel == null) Tab.Direct else Tab.Channels, channel, message)
            }
            else -> ReadingPlace()
        }
        offlineHistory.remember(place, immediate)
    }

    /** A live list updates the bookmark without publishing screen state. On disposal
     * after push the same callback updates only the old Back entry. */
    fun rememberBrowserPosition(visit: Long, position: BrowserPosition?) {
        if (current.visit == visit) {
            listPosition = position
            rememberPlace()
            return
        }
        val index = history.indexOfLast { it.visit == visit }
        if (index < 0) return
        val previous = history[index]
        history[index] = previous.copy(browserPosition = position)
    }

    fun rememberTopicPosition(visit: Long, position: BrowserPosition?) {
        val index = history.indexOfLast { it.visit == visit }
        val previous = history.getOrNull(index) ?: return
        val browser = previous.topicBrowser ?: return
        history[index] = previous.copy(topicBrowser = browser.copy(position = position))
    }
    val localDrafts = drafts.state
    val draftSaveFailed = drafts.writer.failure
    fun retryDraftSave() = drafts.writer.retry()
    suspend fun flushDrafts() = drafts.writer.flush()

    fun browseDrafts(open: Boolean) {
        if (open && (!current.mutesLoaded || current.inspection != null)) return
        current = current.copy(browsingDrafts = open)
    }

    fun putAside(draft: LocalDraft, visit: Long): Boolean {
        val chat = (current.screen as? Screen.Thread)?.chat ?: return false
        if (current.visit != visit || current.inspection != null || !current.mutesLoaded || chat.mutedDirect(current.mutedUsers) ||
            draft.key != chat.key || draft.text.isBlank() || draft.text != current.draft || !drafts.putAside(draft)) return false
        typing.stop()
        current = current.copy(draft = "", sendProblem = null)
        return true
    }

    fun discardDraft(draft: LocalDraft) = discardDrafts(listOf(draft))

    fun discardDrafts(selection: List<LocalDraft>): Boolean {
        if (selection.any { it.chat.mutedDirect(current.mutedUsers) } || !drafts.discard(selection)) return false
        val key = (current.screen as? Screen.Thread)?.chat?.key
        if (selection.any { it.key == key }) {
            typing.stop()
            current = current.copy(draft = "", sendProblem = null)
        }
        return true
    }

    fun openDraft(draft: LocalDraft, reviewed: Boolean = false) {
        val chat = draft.chat
        if (chat.mutedDirect(current.mutedUsers) || !drafts.activate(draft, reviewed)) return
        val target = if (chat is Conversation.Thread) current.subscriptions[chat.channel.id]?.let { chat.copy(channel = it.channel) } ?: chat else chat
        if ((current.screen as? Screen.Thread)?.chat?.key == target.key) {
            typing.stop()
            current = current.copy(draft = draft.text, sendProblem = draft.problem)
        } else dispatch(Action.Open(target))
    }
    private var request: Job? = null
    // Replay live changes and successful writes over an older GET, in arrival order.
    private class PageChanges {
        val updates = mutableListOf<MessageUpdate>()
        val content = mutableListOf<ContentChange>()
        var incomplete = false
            private set

        fun receive(batch: List<MessageUpdate>) {
            updates.addAll(batch)
            // A successful HTTP edit only supplies a preview. Once a later event
            // supplies the real HTML (even the original HTML), it wins on replay.
            if (content.isNotEmpty()) content.removeAll { change -> batch.any {
                it is MessageUpdate.Delete && change.id in it.ids || it is MessageUpdate.Edit &&
                    (it.id == change.id || it.move?.ids?.contains(change.id) == true)
            } }
        }

        fun apply(page: Page, feed: Feed, position: Position, home: Workspace? = null): Page {
            if (updates.isEmpty() && content.isEmpty()) return page
            var rows = page.messages.updated(feed, updates, page.newest && position !is Position.Before,
                page.oldest && position !is Position.After, home, boundary = position) { _, _ -> incomplete = true }
            if (feed.needsDestination(updates)) incomplete = true
            if (updates.changesTopics() && (position is Position.Before || position is Position.After)) rows = rows.filter {
                if (position is Position.Before) it.id < position.id else it.id > (position as Position.After).id
            }
            for (change in content) rows = rows.mapNotNull(change::apply)
            if (rows.isEmpty() && page.messages.isNotEmpty() && (!page.oldest || !page.newest)) incomplete = true
            return page.copy(messages = rows)
        }
    }
    private var pageChanges: PageChanges? = null
    private var topicChanges: TopicActivity? = null

    private class PreviewRequest(val chat: Conversation, val revision: Long, val position: Position, val changes: PageChanges = PageChanges()) {
        lateinit var job: Job
        var failed = false
    }
    private var previewRequest: PreviewRequest? = null

    private suspend fun fetchPage(feed: Feed, position: Position, limit: Int, reuse: Boolean): Page {
        if (reuse && feed is Feed.Chat && position == Position.FirstUnread && limit == historyPageSize) {
            val context = cache.unreadContext(feed, current)
            if (context != null && context.messages.size > 3) {
                // Ask for the anchor and its immediate neighbours. A changed anchor,
                // gap or live update during the check requires a fresh window.
                val check = client.messages(feed, position, 3)
                currentCoroutineContext().ensureActive()
                val first = requireNotNull(context.anchor)
                val index = context.messages.binarySearchBy(first) { it.id }
                val expected = context.messages.subList(maxOf(0, index - 1), minOf(context.messages.size, index + 2))
                if (check.anchor == first && check.messages.size == expected.size && check.oldest == (index == 0) &&
                    check.newest == (index == context.messages.lastIndex) &&
                    check.messages.withChannelPrivacy(current.subscriptions).zip(expected).all { (row, known) ->
                        row.conversation.key == known.conversation.key && row.copy(conversation = known.conversation) == known
                    } && cache.unreadContext(feed, current) == context) return context
            }
        }
        return client.messages(feed, position, limit)
    }

    /** Called from the visible list. A changed viewport drops the rest of the batch;
     * the one GET already in progress can be used by a tap on that same row. */
    suspend fun prefetch(visit: Long, visible: List<Pair<Conversation, Long>>) {
        val revision = cache.revision
        for ((chat, last) in visible.distinctBy { it.first.key }.take(8)) {
            previewRequest?.job?.join()
            currentCoroutineContext().ensureActive()
            if (current.visit != visit || current.loading || current.problem != null || !current.mutesLoaded ||
                cache.queue == null || cache.revision != revision || !cache.roomForPreview) return
            val screen = current.screen
            val inbox = (screen as? Screen.Results)?.inbox == true
            if (!inbox && screen !is Screen.Topics && screen != Screen.Home(Tab.Recent) && screen != Screen.Home(Tab.Direct)) return
            val position = if (inbox) Position.FirstUnread else reading.state.value.options?.landing?.position(Screen.Thread(chat)) ?: return
            if (last <= 0 || chat.key in current.topicMoves || chat.mutedDirect(current.mutedUsers)) continue
            if (chat is Conversation.Direct && chat.people.any { it.name == "#${it.id}" }) continue
            if (chat is Conversation.Thread && (!cache.channels || current.subscriptions[chat.channel.id]?.channel != chat.channel ||
                    current.topicRules.canonical(chat.topic) != chat.topic ||
                    chat.visibility(current.policies, current.subscriptions) == TopicVisibility.Muted)) continue
            val feed = Feed.Chat(chat)
            if (outbox.snapshot(feed).isNotEmpty()) continue
            if (position == Position.FirstUnread) {
                if (cache.unreadAnchor(chat, current) == null || cache.unreadPreview(chat, current) != null) continue
            } else if (cache.forDisplay(feed, current) != null) continue
            val pending = PreviewRequest(chat, revision, position)
            pending.job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val snapshot = fetchPage(feed, position, historyPageSize, reuse = true)
                    ensureActive()
                    if (revision != cache.revision || outbox.snapshot(feed).isNotEmpty()) return@launch
                    if (position == Position.Latest && (!snapshot.newest || (snapshot.messages.lastOrNull()?.id ?: 0) < last) ||
                        snapshot.messages.any { it.conversation.key != chat.key }) return@launch
                    links.topics.load { snapshot }
                    val updated = pending.changes.apply(snapshot, feed, position)
                    if (pending.changes.incomplete) return@launch
                    val page = updated.copy(messages = updated.messages.withChannelPrivacy(current.subscriptions))
                    emojiFrequency.record(page.messages)
                    if (position == Position.FirstUnread) cache.rememberUnread(chat, page, current, revision)
                    else cache.rememberPreview(chat, page, revision)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // A foreground open still gets the normal error and retry path.
                    pending.failed = true
                } finally {
                    if (previewRequest === pending) previewRequest = null
                }
            }
            previewRequest = pending
            pending.job.join()
            if (pending.failed) return
        }
    }

    private fun receiveTopics(arrivals: List<MessageUpdate.New>) {
        val visible = (current.screen as? Screen.Topics)?.channel
        val activity = mutableMapOf<Long, TopicActivity>()
        for ((message) in arrivals) {
            val chat = message.conversation as? Conversation.Thread ?: continue
            activity.getOrPut(chat.channel.id) { TopicActivity() }.record(chat.topic, message.id)
            if (chat.channel.id == visible?.id) topicChanges?.record(chat.topic, message.id)
        }
        val cached = cache.updateTopics(activity, visible)
        searchSuggestions.receiveTopics(activity)
        conversationSearch.receiveTopics(activity)
        quotes.receiveTopics(activity)
        if (visible != null) activity[visible.id]?.let { current = current.copy(topics = cached ?: it.merge(current.topics)) }
    }

    private fun updateCache(updates: List<MessageUpdate>) {
        emojiFrequency.receive(updates)
        restartChanges?.receive(updates)
        previewRequest?.changes?.receive(updates)
        val revised = updates.hasRevisions()
        if (revised) for (index in history.indices) {
            val previous = history[index]
            val feed = previous.feed ?: continue
            val rows = previous.messages.updated(feed, updates, !previous.newer, !previous.more, current.takeIf { previous.isCombined })
            if (rows !== previous.messages) history[index] = previous.withRevisions(rows)
        }
        cache.update(updates, current) { visit ->
            if (current.visit == visit) return@update current.problem == null
            val index = history.indexOfLast { it.visit == visit }
            val previous = history.getOrNull(index) ?: return@update false
            if (revised) return@update true
            val rows = previous.messages.updated(requireNotNull(previous.feed), updates, tail = false)
            if (rows !== previous.messages) history[index] = previous.copy(messages = rows)
            true
        }
    }

    private fun Workspace.withRevisions(rows: List<Message>): Workspace {
        val next = copy(messages = rows, more = more && rows.isNotEmpty(), newer = newer && rows.isNotEmpty(),
            sentId = sentId?.takeUnless { messages.messageById(it) != null && rows.messageById(it) == null },
            verifiedEmptyDirect = verifiedEmptyDirect && rows.isEmpty())
        fun surviving(id: Long): Long? = if (next.transcriptMessage(id) != null) id else
            next.transcriptMessages().let { visible -> visible.lastOrNull { it.id < id }?.id ?: visible.firstOrNull()?.id }
        if (visit == current.visit) readingMessage = readingMessage?.let(::surviving)
        return next.copy(feedAnchor = feedAnchor?.let(::surviving))
    }

    /** A move carries no sender or body for rows outside the local windows. Ask for
     * just those IDs when an open destination needs them. Never infer a private
     * destination from the source channel's name or a topic-move notification. */
    private suspend fun resolveUpdates(batch: Set<Change>): Set<Change> {
        val change = batch.filterIsInstance<Change.MessageUpdates>().singleOrNull() ?: return batch
        if (change.items.none { it is MessageUpdate.Edit && it.move != null }) return batch
        val joined = if (cache.channels && !subscriptionsStale && !batch.affectDirectory()) current.subscriptions else emptyMap()
        val resolved = change.items.resolveArrivals(joined).resolveMoves(joined) { id ->
            current.messages.messageById(id) ?: cache.message(id) ?: lookup.state.value?.messages?.messageById(id)
        }
        val missing = mutableMapOf<Long, Conversation.Thread>()
        val feed = current.feed
        val lookupPage = lookup.state.value
        for (update in resolved) {
            if (update is MessageUpdate.Delete) update.ids.forEach(missing::remove)
            if (update !is MessageUpdate.Edit) continue
            val move = update.move ?: continue
            move.ids.forEach(missing::remove)
            val target = move.destination ?: continue
            val secondary = (lookupPage?.liveFeed as? Feed.Chat)?.includes(target) == true || previewRequest?.chat?.key == target.key
            val open = feed is Feed.Chat && feed.includes(target) || feed is Feed.ChannelHistory && feed.includes(target) ||
                current.isCombined && current.inHome(target) == true
            if (!open && !secondary) continue
            for (id in move.ids) if (id !in move.rows && (secondary || pageChanges != null ||
                (!current.more || id >= (current.messages.firstOrNull()?.id ?: 0L)) &&
                (!current.newer || id <= (current.messages.lastOrNull()?.id ?: Long.MAX_VALUE)))) missing[id] = target
        }
        val extra = if (missing.size in 1..historyPageSize && client.supportsMessageIds) {
            try {
                client.messagesById(missing.keys).filter { row ->
                    val thread = row.conversation as? Conversation.Thread
                    thread != null && missing[row.id]?.key == thread.key && missing[row.id]?.channel?.name == thread.channel.name
                }.associateBy { it.id }
            } catch (_: ChatFailure) { emptyMap() }
        } else emptyMap()
        currentCoroutineContext().ensureActive()
        val hydrated = if (extra.isEmpty()) resolved else resolved.map { update ->
            if (update !is MessageUpdate.Edit || update.move == null) return@map update
            val move = update.move
            val incoming = extra.filter { (id, row) -> id in move.ids && row.conversation.key == move.destination?.key }
            val rows = incoming.mapNotNull { (id, row) -> update.applyTo(row.withChannelPrivacy(joined))?.let { id to it } }
            update.copy(move = move.copy(rows = move.rows + rows))
        }
        return batch - change + Change.MessageUpdates(hydrated)
    }

    private fun confirm(update: MessageUpdate, stars: Int? = current.starCount, unread: UnreadMark? = null) {
        pageChanges?.updates?.add(update)
        updateCache(listOf(update))
        lookup.confirm(update)
        if (update is MessageUpdate.Flags) offlineHistory.confirmed(update)
        if (update is MessageUpdate.Flags && update.flag == MessageUpdate.Flag.Read && update.enabled)
            clearAlerts(AlertRemoval(update.ids, update.all))
        val counts = if (update is MessageUpdate.Flags && update.flag == MessageUpdate.Flag.Read)
            current.unreads?.let { pending.confirmedReads.confirm(it, update.ids, unread) } else current.unreads
        current = current.copy(messages = current.messages.withMetadata(update), starCount = stars, unreads = counts)
    }
    private var names: Job? = null
    private var inspection: Job? = null
    private var moveCheck: Job? = null
    private var postingRequest: Job? = null
    private var postingCheck: PostingCheck? = null
    private var subscriptionsStale = false
    private var emptyThreadWindow = false
    private var postingUsesTopicList = false
    private val reads = mutableMapOf<Long, Job>()
    val typing = Typing(client, scope)
    val availability = Availability(client, scope)
    val guests = GuestDirectory(client, scope, cache)
    val account = AccountDetails(client, scope, keyStorage, guests::learnProfile)
    val cloudConversion = (client as? CloudConversionClient)?.let { CloudConversion(it, WorkspaceId(client.webOrigin, client.me.id), scope) }
    val users = OrganizationUsers(client, scope, cache) { id, status -> availability.apply(setOf(Change.Statuses(mapOf(id to status)))) }
    val profiles = Profiles(client, scope, cache, users, guests) { current.mutedUsers.takeIf { current.mutesLoaded } }
    val groups = UserGroups(client, scope, cache, ::channelPermissionsChanged) { current.mutedUsers }
    val views = NavigationViews(client, scope)
    val viewPins = ViewPins(scope, pinStorage)

    suspend fun pinTopics(channel: Channel): List<Topic> {
        fun checkSubscription() {
            scope.ensureActive()
            if (subscriptionsStale || current.subscriptions[channel.id]?.channel != channel) throw ChatFailure(Problem.Unsubscribed)
        }
        checkSubscription()
        // A subscription change invalidates the cache. Don't retry a stale request for a channel we may have left.
        val topics = try { cache.lookupTopics(channel, client, retry = false) } catch (e: ChatFailure) {
            checkSubscription()
            throw e
        }
        checkSubscription()
        return topics
    }

    val folders = ChannelFolders(client, scope)
    val defaults = DefaultChannels(client, scope)
    val invitations = Invitations(client, scope)
    val preferences: Preferences = Preferences(client, scope, zoneStorage) {
        library.draftsDisabled()
        draftSync.reset()
    }
    val summaries = TopicSummaries(client, cache) { current.summaryTarget(preferences.state.value) }
    val pushDevices = PushDevices(client, scope) { preferences.state.value.supportsDevices }
    val broadcasts = BroadcastChecks(client, scope) { current }
    val audience = ComposeAudience(client, scope, profiles.subscriptions) { current }
    val transcriptPeople = TranscriptPeople(client, scope)
    val searchSuggestions = SearchSuggestions(client, scope, cache)
    val directs = DirectConversations(client, scope, cache, { current }, guests::peopleById) { dispatch(Action.Open(it)) }
    val conversationSearch = ConversationSearch(client, scope, cache, directs, { state.value }, { !subscriptionsStale }, {
        // Most queue changes already refresh subscriptions. A restricted DM can have a
        // separate posting check, so a missing snapshot may still need a directory read.
        if (current.screen == Screen.Home(Tab.Channels)) request?.join() else postingRequest?.join()
        if (subscriptionsStale) {
            val rows = client.subscriptions().associateBy { it.channel.id }
            currentCoroutineContext().ensureActive()
            subscriptionsStale = false
            current = current.copy(subscriptions = rows)
        }
    }, { dispatch(Action.SelectChannel(it)) }, { push(Screen.Thread(it)) })
    val quotes = MessageQuotes(client, scope, { current }, drafts, cache, { push(Screen.Thread(it)) }, ::canAppendQuote, ::postingIssue, ::appendQuote)
    fun share(text: String, files: List<Upload> = emptyList()) {
        interaction()
        quotes.share(text, files)
    }
    val reports = Reports(client, scope)
    val alerts = AlertWords(client, scope) { cache.queue }
    val emoji = EmojiManager(client, scope) { cache.users }
    val emojiFrequency = EmojiFrequency(client.me.id)
    val downloads = Downloads(client, scope)
    val uploads = MyUploads(client, scope, cache) { chat, id, view ->
        if (!current.mutesLoaded || chat.mutedDirect(current.mutedUsers)) throw ChatFailure(Problem.Forbidden)
        push(Screen.Thread(chat, id), returnUploads = view)
    }

    private fun attachmentTarget(editing: Long?): Conversation? {
        if (editing != null) return current.editTarget(client.me.id)?.takeIf { it.id == editing && current.changing == null }?.conversation
        if (current.inspection != null || !current.mutesLoaded) return null
        return (current.screen as? Screen.Thread)?.chat?.takeIf(::canAppendQuote)
    }

    fun canAttachUpload(editing: Long? = current.inspection?.takeIf { it.detail == Detail.Edit }?.id) = attachmentTarget(editing) != null

    fun convertPaste(paste: PastedText, visit: Long, editing: Long? = null) {
        val chat = attachmentTarget(editing) ?: return
        val draft = drafts[chat.key]
        val view = current.inspection
        fun valid(): Boolean {
            if (visit != current.visit || attachmentTarget(editing)?.key != chat.key) return false
            return if (editing == null) drafts[chat.key] === draft && current.draft == paste.current.text
            else current.inspection === view && view?.edit == paste.current
        }
        val tools = if (editing == null) composer else editTools
        tools.reviewPaste(PasteConversion(paste, ::valid) { next ->
            if (view == null) dispatch(Action.Edit(next.text)) else updateEdit(view, next)
        })
    }

    fun attachUpload(file: OwnedFile) {
        val panel = uploads.state.value ?: return
        if (panel.busy || file != panel.selected || !canAttachUpload()) return
        uploads.close()
        val tools = if (current.inspection?.detail == Detail.Edit) editTools else composer
        tools.insert(file.attachment)
    }
    val calls = CallLinks(client, scope, ::attachmentTarget)
    val gifs = GifPicker(scope) { target ->
        target.visit == current.visit && canAttachUpload(target.editing) &&
            if (target.editing == null) current.draft == target.selection.text else current.inspection?.edit == target.selection
    }
    private suspend fun registeredWorkspace(): Workspace = withTimeoutOrNull(15_000) { state.first { it.mutesLoaded } }
        ?: throw ChatFailure(Problem.Network)

    private fun checkLinkEditors() {
        val delivery = schedule.state.value
        val saved = library.state.value
        if (current.inspection?.detail == Detail.Edit || views.state.value.editor != null || users.state.value?.managed != null ||
            delivery?.editing != null || delivery?.confirmed != null || delivery?.busy == true ||
            saved?.editing != null || saved?.busy == true) throw ChatFailure(Problem.Forbidden)
    }

    private fun openLinkedView(destination: BuiltInView) {
        checkLinkEditors()
        val view = NavigationView(destination.fragment, pinned = false)
        if (!view.available(preferences.state.value.featureLevel) || current.inspection != null || current.moving != null)
            throw ChatFailure(Problem.Forbidden)
        schedule.close()
        library.close()
        browseDrafts(false)
        openView(view)
    }

    fun dismissLinkedDialog() {
        if (current.linkedDialog != null) current = current.copy(linkedDialog = null)
    }

    private suspend fun openLinkedPanel(link: PanelLink) {
        skipStartup()
        registeredWorkspace()
        currentCoroutineContext().ensureActive()
        fun checkReady() {
            checkLinkEditors()
            channels.checkLinkEditors()
            if (link is PanelLink.Identified && link.id <= 0 || current.moving != null || !current.mutesLoaded || mutes.panel.value != null ||
                groups.state.value.edit != null || groups.state.value.saving || groups.state.value.profile != null ||
                profiles.state.value?.let { it.editor != null || it.picture } == true || profiles.subscriptions.state.value != null)
                throw ChatFailure(Problem.Forbidden)
            // These panels can hold unsaved input or a review. Never reset one from an intent.
            if (link !is PanelLink.Identified && (organization.state.value != null || invitations.state.value != null ||
                users.state.value != null || account.panel.value != null || alerts.panel.value != null ||
                emoji.panel.value != null || uploads.state.value != null || folders.state.value.open ||
                defaults.state.value != null || current.topicBrowser != null || availability.editor.value != null))
                throw ChatFailure(Problem.Forbidden)
        }
        checkReady()
        // A second explicit destination supersedes the first, including its pending reads.
        // Keep ordinary group navigation intact when opening a member's profile.
        fun replacePanels() {
            dismissLinkedDialog()
            if (link !is PanelLink.ChannelSettings && channels.linked) channels.close()
            if (link !is PanelLink.Profile && profiles.state.value?.linkedId != null) profiles.close()
            if (link !is PanelLink.Group && groups.state.value.link != null) groups.close()
        }
        when (link) {
            is PanelLink.Profile -> {
                if (link.id in current.mutedUsers) throw ChatFailure(Problem.Forbidden)
                replacePanels()
                profiles.open(link.id, linked = true)
            }
            is PanelLink.Group -> {
                replacePanels()
                groups.openLinked(link)
            }
            is PanelLink.ChannelSettings -> channels.openLinked(link) {
                checkReady()
                replacePanels()
            }
            is OrganizationLink -> organization.openLinked(link) {
                checkReady()
                replacePanels()
            }
            is DirectoryLink -> {
                replacePanels()
                users.openLinked(link)
            }
            is LinkedDialog -> {
                replacePanels()
                current = current.copy(linkedDialog = link)
            }
            is SettingsLink -> {
                val level = preferences.state.value.featureLevel
                if (link == SettingsLink.Topics && level < 134 || link == SettingsLink.Folders && folders.state.value.limits == null ||
                    link == SettingsLink.Invite && level < 261) throw ChatFailure(Problem.Forbidden)
                replacePanels()
                when (link) {
                    SettingsLink.Profile -> profiles.open(client.me.id, linked = true)
                    SettingsLink.AlertWords -> alerts.open()
                    SettingsLink.Uploads -> uploads.open()
                    SettingsLink.Topics -> current = current.copy(topicBrowser = TopicBrowser(), topicFailure = null)
                    SettingsLink.MutedUsers -> mutes.list()
                    SettingsLink.Emoji -> emoji.open()
                    SettingsLink.Folders -> folders.open()
                    SettingsLink.DefaultChannels -> defaults.open()
                    SettingsLink.Invitations -> invitations.open()
                    SettingsLink.Invite -> invitations.openLinkedForm()
                }
            }
        }
    }

    val links = ConversationLinks(client, scope, cache, { state.value }, { preferences.state.value.featureLevel }, ::registeredWorkspace,
        ::openLinkedView, ::openLinkedPanel, verifyExternal = { screen ->
        val chat = (screen as? Screen.Thread)?.chat
        if (chat is Conversation.Direct) {
            // Account activation can finish before the first registration snapshot.
            val ready = registeredWorkspace()
            if (chat.mutedDirect(ready.mutedUsers)) throw ChatFailure(Problem.Forbidden)
        }
        checkLinkEditors()
    }) { screen, messageLink, returnAnchor ->
        if (folders.state.value.open) folders.back()
        composer.close()
        if (returnAnchor != null && (screen != current.screen || !current.pausedForLink)) {
            current = current.copy(feedAnchor = returnAnchor, jump = current.jump + 1, sentId = null)
            push(screen, pausedForLink = true)
        } else if (screen is Screen.Topics && screen.channel.id !in current.subscriptions) {
            channels.details(screen.channel, joined = false)
        } else if (screen != current.screen) push(screen, pausedForLink = messageLink)
        else show(Workspace(screen = screen, pausedForLink = messageLink))
    }
    val lookup = ComposeLookup(client, scope, links.topics, { current }, { preferences.state.value.featureLevel }, cache, downloads) {
        outbox.snapshot(it).isEmpty()
    }
    val mutes = UserMutes(client, scope) { ids ->
        val chat = (current.screen as? Screen.Thread)?.chat
        if (chat?.mutedDirect(ids) == true) typing.stop()
        val viewing = current.inspection?.id
        val hide = viewing != null && current.messages.messageById(viewing)?.sender?.id in ids
        if (hide) {
            inspection?.cancel()
            calls.close()
        }
        if (chat?.mutedDirect(ids) == true) calls.close()
        if (profiles.subscriptions.state.value?.person?.id in ids) profiles.subscriptions.close()
        if (ids != current.mutedUsers) {
            offlineHistory.mutesChanged(ids)
            draftSync.refresh()
        }
        current = current.copy(mutedUsers = ids, mutesLoaded = true, inspection = current.inspection.takeUnless { hide })
        profiles.muted(ids)
        profiles.hideMutedOwner(ids)
        lookup.checkAudience()
        stopInvalidEdit()
    }
    private var refreshGeneration = 0L
    private var awaitingHome = true
    private val launching = MutableStateFlow<LaunchPreview?>(null)
    val preview = launching.asStateFlow()

    fun restorePreview(value: LaunchPreview) {
        if (awaitingHome && refreshGeneration == 0L && offlineHistory.state.value.enabled &&
            value.copy.available(System.currentTimeMillis() / 1000)) {
            launching.value = value
            offlineHistory.resume(value.copy)
        }
    }

    private fun cancelResume() {
        restartingFeed?.cancel()
        restartingFeed = null
        restartChanges = null
    }

    fun dismissPreview() {
        cancelResume()
        pendingPlace = null
        launching.value = null
    }

    private suspend fun resumeFeed(place: FeedPlace, preview: LaunchPreview?) {
        val queue = cache.queue ?: return
        fun active() = awaitingHome && pendingPlace === place && cache.queue === queue
        if (subscriptionsStale) postingRequest?.join()
        if (!active()) return
        val live = current
        val revision = cache.revision
        val level = preferences.state.value.featureLevel
        val changes = PageChanges()
        restartChanges = changes
        val result = try {
            if (subscriptionsStale || !canBookmark) null else place.resolve(client, live, level)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
        currentCoroutineContext().ensureActive()
        if (!active()) return
        restartingFeed = null
        restartChanges = null
        if (preview?.navigated == true) {
            awaitingHome = false
            pendingPlace = null
            resumeReading(preview)
            return
        }
        val page = result?.page?.let { snapshot ->
            val anchor = place.at.message?.let { Position.Around(it) } ?: Position.Latest
            changes.apply(snapshot, requireNotNull(result.state.feed), anchor, live.takeIf { result.state.isCombined })
        }
        val target = place.at.message
        val restored = target?.let { page?.messages?.messageById(it) }
        if (result == null || changes.incomplete || target != null &&
            (restored == null || restored.collapsed || restored.conversation.key != place.position?.conversation) ||
            cache.revision != revision || subscriptionsStale || current.subscriptions !== live.subscriptions ||
            current.topicSettings !== live.topicSettings || current.mutedUsers != live.mutedUsers ||
            current.topicMoves != live.topicMoves || preferences.state.value.featureLevel != level) {
            bookmarks?.remember(null, immediate = true)
            openHome(paused = true)
            return
        }
        history.clear()
        if (result.state.screen !is Screen.Home) history.addLast(Workspace())
        show(result.state, page, restarting = true)
        if (page != null) {
            emojiFrequency.record(page.messages)
            if ((current.screen as? Screen.Results)?.inbox == true) resolveInboxNames()
            if (current.feed is Feed.Results && changes.updates.isNotEmpty()) load(silent = true, reconcile = true)
            links.topics.load { page }
        }
    }

    private suspend fun resumeReading(value: LaunchPreview) {
        // The offline refresh has already checked subscription, mute, retention
        // and message identity, including any earlier messages saved by hand.
        offlineHistory.state.first { !it.busy }
        if (launching.value !== value) return
        val fresh = offlineHistory.state.value
        dismissPreview()
        if (fresh.busy || fresh.problem != null || fresh.copy == null || cache.queue == null) return
        when (val screen = value.resolve(fresh.copy, System.currentTimeMillis() / 1000)) {
            is Screen.Thread -> push(screen, pausedForLink = true)
            is Screen.Topics -> push(screen)
            is Screen.Home -> if (screen != current.screen) dispatch(Action.Select(screen.tab)) else rememberPlace()
            else -> if (preferences.state.value.home?.view in listOf(BuiltInView.Inbox, BuiltInView.Feed)) goHome()
        }
    }
    private fun channelsChanged() {
        val changes = setOf(Change.Channels)
        cache.invalidate(changes)
        offlineHistory.apply(changes, current)
        library.apply(changes)
        schedule.apply(changes)
    }

    private fun channelPermissionsChanged() {
        channelsChanged()
        subscriptionsStale = true
        current = current.copy(permissionVersion = current.permissionVersion + 1)
        postingCheck = PostingCheck(client)
        checkPosting()
        if (current.screen == Screen.Home(Tab.Channels)) load(silent = true)
    }

    val channels = Channels(client, scope, muted = { current.mutedUsers }, defaults = { preferences.state.value.channelDefaults },
        liveSubscriptions = { current.subscriptions.takeIf { cache.channels && !subscriptionsStale } }, optionsChanged = { subscription ->
        val before = current.subscriptions[subscription.channel.id]
        current = current.copy(subscriptions = current.subscriptions + (subscription.channel.id to subscription))
        if (before?.options?.muted != subscription.options.muted) offlineHistory.apply(setOf(Change.Channels), current)
        if (before?.posting != subscription.posting) checkPosting()
    }, permissionsChanged = ::channelPermissionsChanged, removed = { id ->
        channelsChanged()
        subscriptionsStale = true
        current = current.copy(subscriptions = current.subscriptions - id, permissionVersion = current.permissionVersion + 1)
        history.removeAll { it.screen.channelContext?.id == id }
        if (current.screen.channelContext?.id == id) show(history.removeLastOrNull() ?: Workspace(screen = Screen.Home(Tab.Channels)))
        else dispatch(Action.Refresh)
    }, codeChanged = { id, tag ->
        current.subscriptions[id]?.let { row ->
            current = current.copy(subscriptions = current.subscriptions + (id to row.copy(codeTag = tag)))
        }
    }, channelChanged = { info, joined ->
        channelsChanged()
        val id = info.channel.id
        val updated = Subscription(info.channel, current.subscriptions[id]?.options ?: ChannelOptions(), info.topics, info.folder,
            info.posting, info.codeTag.orEmpty(), current.subscriptions[id]?.recentlyActive)
        fun Screen.updatedChannel(): Screen = if (channelContext?.id != id) this else when (this) {
            is Screen.Thread -> copy(chat = (chat as Conversation.Thread).copy(channel = info.channel))
            is Screen.Timeline -> copy(channel = info.channel)
            is Screen.Topics -> Screen.Topics(info.channel)
            else -> this
        }
        for (index in history.indices) {
            val prior = history[index]
            if (prior.screen.channelContext?.id == id) history[index] = prior.copy(screen = prior.screen.updatedChannel())
        }
        val screen = current.screen.updatedChannel()
        if (joined || screen.channelContext?.id == id) {
            current = current.copy(screen = screen, subscriptions = if (joined) current.subscriptions + (id to updated) else current.subscriptions - id)
            checkPosting()
            load(silent = screen !is Screen.Topics, reconcile = true)
        }
    }) { joined ->
        channelsChanged()
        if (current.subscriptions[joined.id]?.topics == TopicPolicy.GeneralOnly) dispatch(Action.Open(Conversation.Thread(joined, "")))
        else dispatch(Action.OpenChannel(joined))
    }
    val organization = OrganizationSettings(client, scope, { current.mutedUsers }, { current.messageRules.now() }, groups::invalidate) {
        channels.apply(setOf(Change.Retention(it)))
    }
    private fun canReply(chat: Conversation) = current.topicIssue(chat) == null && current.postingIssue(chat) == null &&
        chat.key !in current.topicMoves && current.deletingTopic != chat.key

    private fun checkPosting() {
        postingRequest?.cancel()
        postingUsesTopicList = false
        val channel = current.screen.channelContext
        val check = postingCheck
        val direct = (current.screen as? Screen.Thread)?.chat as? Conversation.Direct
        if (direct != null && check != null && current.messageRules.direct != null) {
            current = current.copy(posting = PostingIssue.Checking, verifiedExistingTopic = false)
            postingRequest = scope.launch(start = CoroutineStart.UNDISPATCHED) {
                val issue = try { check.direct(direct, current.messageRules.direct) }
                    catch (_: Exception) { ensureActive(); PostingIssue.Retry }
                ensureActive()
                current = current.copy(posting = issue)
                if (current.postingIssue(direct) != null && current.inspection?.detail != Detail.Edit) {
                    typing.stop()
                    calls.close()
                }
            }
            return
        }
        if (check == null || channel == null && (!subscriptionsStale || current.screen == Screen.Home(Tab.Channels))) {
            current = current.copy(posting = null, verifiedExistingTopic = false)
            return
        }
        current = current.copy(posting = channel?.let { PostingIssue.Checking }, verifiedExistingTopic = false)
        postingRequest = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var existing = false
            val issue = try {
                if (subscriptionsStale) {
                    val rows = client.subscriptions().associateBy { it.channel.id }
                    ensureActive()
                    subscriptionsStale = false
                    current = current.copy(subscriptions = rows)
                }
                if (channel == null) return@launch
                val subscription = current.subscriptions[channel.id]
                val grant = if (subscription == null && current.screen is Screen.Timeline) PostingIssue.Unavailable
                    else check.issue(channel, subscription)
                ensureActive()
                val thread = (current.screen as? Screen.Thread)?.chat as? Conversation.Thread
                if (grant == PostingIssue.RepliesOnly && thread != null && emptyThreadWindow) {
                    postingUsesTopicList = true
                    existing = check.replyIssue(thread) == null
                }
                grant
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Server
                if (channel == null) {
                    current = current.copy(problem = problem)
                    return@launch
                }
                if (problem == Problem.Forbidden || problem == Problem.MissingChannel) PostingIssue.Unavailable else PostingIssue.Retry
            }
            ensureActive()
            current = current.copy(posting = issue, verifiedExistingTopic = existing)
            if (current.postingIssue((current.screen as? Screen.Thread)?.chat) != null && current.inspection?.detail != Detail.Edit) typing.stop()
        }
    }

    private suspend fun postingIssue(chat: Conversation): PostingIssue? {
        val check = postingCheck ?: return null
        if ((current.screen as? Screen.Thread)?.chat?.key == chat.key) return current.postingIssue(chat)
        val issue = when (chat) {
            is Conversation.Direct -> check.directDestination(chat, current.messageRules.direct)
            is Conversation.Thread -> if (subscriptionsStale) PostingIssue.Retry else check.issue(chat, current.subscriptions[chat.channel.id])
        }
        currentCoroutineContext().ensureActive()
        return if (postingCheck !== check) PostingIssue.Retry else issue
    }

    private fun savedFeatures() = preferences.state.value.savedFeatures
    private fun savedComposer(chat: Conversation?, text: String, active: () -> String?, change: (String) -> Unit): SavedComposer =
        SavedComposer(client, scope, cache, ::savedFeatures, { current }, ::postingIssue, gifs, calls.options.value,
            uploads::invalidate, chat, text, active, change)

    private fun updateSavedComposers(changes: Set<Change>) {
        schedule.composer?.apply(changes, calls.options.value)
        library.composer?.apply(changes, calls.options.value)
    }
    private val scheduledDrafts = ScheduledDrafts(client, drafts, ::postingIssue, allowed = { chat ->
        current.mutesLoaded && !drafts.sending(chat.key) && canReply(chat) && !chat.mutedDirect(current.mutedUsers)
    }) { draft ->
        if (drafts.activate(draft)) {
            val screen = Screen.Thread(draft.chat)
            if ((current.screen as? Screen.Thread)?.chat?.key == draft.chat.key) show(Workspace(screen = screen)) else push(screen)
        }
    }
    val schedule = Schedule(client, scope, ::savedFeatures, broadcasts, cache, destinations = quotes, reclaim = scheduledDrafts::reclaim, canSend = ::canReply,
        postingIssue = ::postingIssue, openComposer = ::savedComposer, navigate = { chat, mark ->
        if (chat.mutedDirect(current.mutedUsers)) throw ChatFailure(Problem.Forbidden)
        push(Screen.Thread(chat, mark.messageId), returnReminder = mark.id)
    }) { chat, text ->
        if (drafts[chat.key]?.text == text) {
            drafts.edit(chat, "")
            if ((current.screen as? Screen.Thread)?.chat?.key == chat.key) current = current.copy(draft = "", sendProblem = null)
        }
    }
    val library: Library = Library(client, scope, ::savedFeatures, cache, draftsChanged = { draftSync.refresh() },
        openComposer = ::savedComposer, destinations = quotes, prepareRemoval = { draftSync.prepareRemoval(it) }) { entry ->
        val to = entry.to
        if (to != null && preferences.state.value.syncComposer) {
            if (current.mutesLoaded && !to.mutedDirect(current.mutedUsers) && drafts.openServer(to, entry)) {
                typing.stop()
                if ((current.screen as? Screen.Thread)?.chat?.key == to.key) current = current.copy(draft = entry.text, sendProblem = null)
                else dispatch(Action.Open(to))
            }
        } else {
            if (to != null && (current.screen as? Screen.Thread)?.chat?.key != to.key) dispatch(Action.Open(to))
            val prefix = current.draft.let { if (it.isEmpty() || it.last().isWhitespace()) it else "$it\n" }
            if (current.draft != entry.text) dispatch(Action.Edit(prefix + entry.text))
        }
    }
    private val draftSync: ComposerDraftSync = ComposerDraftSync(client, drafts, preferences.state, library, allowed = { chat ->
        current.mutesLoaded && !chat.mutedDirect(current.mutedUsers) && current.topicIssue(chat) != TopicIssue.TooLong &&
            chat.key !in current.topicMoves && current.deletingTopic != chat.key
    }) { draft ->
        if ((current.screen as? Screen.Thread)?.chat?.key == draft.key) current = current.copy(draft = draft.text)
    }
    private var draftWatcher: Job? = null
    val draftSyncIssues = draftSync.problems
    val serverDraftDestinations = draftSync.available
    fun checkDraftSync() = draftSync.refresh()

    fun pickSnippet(entry: SavedText.Snippet, target: SnippetTarget): Selection? {
        if (target.visit != current.visit) return null
        if (target.editing != null) {
            if (current.editTarget(client.me.id)?.id != target.editing || current.inspection?.edit != target.selection ||
                current.changing != null) return null
        } else {
            val chat = (current.screen as? Screen.Thread)?.chat ?: return null
            if (current.inspection != null || current.draft != target.selection.text ||
                chat.mutedDirect(current.mutedUsers)) return null
        }
        return library.pick(entry, target)
    }

    val composer = ComposerTools(client, scope, { canAttachUpload(null) }, { current.uploadLimitMiB }, append = { link ->
        val prefix = current.draft.let { if (it.isBlank() || it.endsWith('\n')) it else "$it\n" }
        dispatch(Action.Edit("$prefix$link\n"))
    }, uploadsChanged = uploads::invalidate)
    val editTools = ComposerTools(client, scope, {
        current.inspection?.detail == Detail.Edit && canAttachUpload()
    }, { current.uploadLimitMiB }, append = { link ->
        val view = current.inspection
        if (view?.edit != null) updateEdit(view, view.edit.insertBlock(link))
    }, uploadsChanged = uploads::invalidate)

    fun updateEdit(view: Inspection, selection: Selection) {
        val active = current.inspection ?: return
        if (active.edit == null || active.info !== view.info || current.changing != null || current.editTarget(client.me.id) == null) return
        current = current.copy(inspection = active.copy(edit = selection))
        if (selection.text != active.edit.text) dispatch(Action.Typing(active.id))
    }

    init { load() }

    /** A pending external intent takes priority even before the user accepts it. */
    fun skipStartup() {
        dismissPreview()
        awaitingHome = false
    }

    fun interaction() {
        skipStartup()
        availability.interaction()
    }

    /** A feed or search hit anchors Back, not a private reply to its author. */
    fun replyTo(message: Message, kind: Reply, visit: Long): Boolean {
        if (visit != current.visit || !current.mutesLoaded || current.inspection != null || current.moving != null) return false
        val screen = current.screen
        if (screen !is Screen.Thread && screen !is Screen.Timeline && (screen !is Screen.Results || screen.inbox)) return false
        val live = current.transcriptMessage(message.id) ?: return false
        if (live.sender != message.sender || live.sender.id in current.mutedUsers || live.conversation.key != message.conversation.key ||
            live.conversation.mutedDirect(current.mutedUsers) || screen is Screen.Thread && screen.chat.key != live.conversation.key) return false
        val chat = if (kind == Reply.Sender) Conversation.Direct.of(listOf(live.sender), client.me) else live.conversation
        if (drafts.sending(chat.key) || kind == Reply.Mention && (chat !is Conversation.Thread || !canAppendQuote(chat))) return false
        if ((screen as? Screen.Thread)?.chat?.key != chat.key) {
            if (screen !is Screen.Thread) current = current.copy(feedAnchor = live.id)
            push(Screen.Thread(chat, live.id.takeIf { live.conversation.key == chat.key }))
        }
        if (kind == Reply.Mention) dispatch(Action.ReplyMention(live.sender))
        return true
    }

    fun goHome() = openHome(paused = false)

    private fun openHome(paused: Boolean) {
        awaitingHome = false
        val destination = when (preferences.state.value.home) {
            Setting.Home.Inbox -> Screen.Results(Search("is:unread in:home"), inbox = true)
            Setting.Home.Combined -> Screen.Timeline()
            else -> Screen.Home(Tab.Recent)
        }
        history.clear()
        if (destination !is Screen.Home) history.addLast(Workspace())
        show(Workspace(screen = destination, pausedForLink = paused && destination is Screen.Timeline))
    }

    fun openView(view: NavigationView) {
        if (!view.available(preferences.state.value.featureLevel) || views.state.value.editor != null) return
        views.back()
        when (view.builtIn) {
            BuiltInView.Recent -> dispatch(Action.Select(Tab.Recent))
            BuiltInView.Drafts -> browseDrafts(true)
            BuiltInView.Scheduled -> schedule.open(ScheduleKind.Messages)
            BuiltInView.Reminders -> schedule.open(ScheduleKind.Reminders)
            BuiltInView.Inbox -> {
                if (current.screen.navigationView == BuiltInView.Inbox) return
                // Return through consecutive next-unread jumps to the same filtered Inbox.
                val parent = history.indexOfLast { it.screen !is Screen.Thread }
                if (current.screen is Screen.Thread && history.getOrNull(parent)?.screen?.navigationView == BuiltInView.Inbox) {
                    while (history.lastIndex > parent) history.removeLast()
                    dispatch(Action.Back)
                } else push(Screen.Results(requireNotNull(view.query), inbox = true))
            }
            BuiltInView.Feed -> if (current.screen != Screen.Timeline()) push(Screen.Timeline())
            else -> view.query?.let { dispatch(Action.Find(it.text)) }
        }
    }

    fun dispatch(action: Action) {
        val filter = action is Action.FilterRecent || action is Action.FilterDirect || action is Action.FilterChannels ||
            action is Action.FilterTopics || action is Action.FilterInbox
        if (filter) {
            skipStartup()
            listPosition = null
        }
        when (action) {
            is Action.Select -> {
                history.clear()
                show(Workspace(screen = Screen.Home(action.tab)))
            }
            is Action.SelectChannel -> {
                val channel = action.channel
                val view = preferences.state.value.channelView
                when {
                    current.subscriptions[channel.id]?.topics == TopicPolicy.GeneralOnly -> push(Screen.Thread(Conversation.Thread(channel, "")))
                    view == Setting.ChannelView.Feed -> push(Screen.Timeline(channel))
                    view == null || view == Setting.ChannelView.Topics -> push(Screen.Topics(channel))
                    else -> links.open(ChannelSelection(channel, view == Setting.ChannelView.TopUnread,
                        current.topicOrder(channel, preferences.state.value)))
                }
            }
            is Action.OpenChannel -> push(Screen.Topics(action.channel))
            is Action.FilterTopics -> if (current.screen is Screen.Topics) current = current.copy(topicFilter = action.filter)
            is Action.FilterRecent -> if (current.screen == Screen.Home(Tab.Recent)) current = current.copy(recentFilter = action.filter)
            is Action.FilterDirect -> if (current.screen == Screen.Home(Tab.Direct)) current = current.copy(directFilter = action.query)
            is Action.FilterChannels -> if (current.screen == Screen.Home(Tab.Channels)) current = current.copy(channelFilter = action.filter)
            is Action.OpenMatch -> {
                val visible = state.value
                val message = action.match.message
                val chat = message.conversation
                val query = when (visible.screen) {
                    Screen.Home(Tab.Recent) -> visible.recentFilter.query
                    Screen.Home(Tab.Direct) -> visible.directFilter
                    else -> return
                }
                if (action.visit != visible.visit || action.match.keyword != query.trim() || message.id <= 0 || message.collapsed ||
                    !visible.mutesLoaded || message.sender.id in visible.mutedUsers || chat.mutedDirect(visible.mutedUsers) ||
                    message !in visible.messages || chat.key in visible.topicMoves) return
                val page = if (outbox.snapshot(Feed.Chat(chat)).isEmpty()) cache.context(message) else null
                push(Screen.Thread(chat, message.id), pausedForLink = true, matchPage = page)
            }
            is Action.FilterInbox -> if ((current.screen as? Screen.Results)?.inbox == true) {
                val previous = current.feed
                current = current.copy(inboxFilter = action.filter)
                if (current.feed != previous) {
                    current = current.copy(messages = emptyList(), more = false, newer = false, historyLimited = false)
                    if (!restoreInbox()) load()
                }
            }
            is Action.OpenFeed -> push(Screen.Timeline(action.channel))
            Action.DirectFeed -> if (current.screen == Screen.Home(Tab.Direct)) push(Screen.Timeline(direct = true))
            is Action.ToggleChannelFeed -> {
                val channel = action.channel
                val screen = current.screen
                fun Screen?.inChannel() = this == Screen.Topics(channel) ||
                    this is Screen.Thread && (chat as? Conversation.Thread)?.channel == channel
                if (screen.inChannel()) dispatch(Action.OpenFeed(channel))
                else if (screen == Screen.Timeline(channel) && history.lastOrNull()?.screen.inChannel()) dispatch(Action.Back)
            }
            is Action.ViewProfile -> profiles.open(action.person.id)
            is Action.ReplyMention -> {
                if ((current.screen as? Screen.Thread)?.chat !is Conversation.Thread || action.person.id in current.mutedUsers) return
                profiles.close()
                users.close()
                groups.close()
                composer.close()
                val prefix = current.draft.let { if (it.isEmpty() || it.last().isWhitespace()) it else "$it " }
                dispatch(Action.Edit("$prefix${action.person.mention().markdown()} "))
            }
            Action.NewDirect -> push(Screen.Directory)
            is Action.MessageGroup -> {
                val panel = groups.state.value
                val group = panel.selected ?: return
                if (group.id != action.id || group.inactive || panel.loading || panel.problem != null) return
                val people = panel.directory?.recipients(group.id, client.me.id, current.mutedUsers).orEmpty()
                if (!current.mutesLoaded || people.isEmpty()) return
                if (people.size == 1) dispatch(Action.Open(Conversation.Direct.of(people, client.me)))
                else {
                    if (current.screen == Screen.Directory) groups.close() else push(Screen.Directory)
                    current = current.copy(recipients = people)
                }
            }
            Action.NewGroup -> {
                val chat = (current.screen as? Screen.Thread)?.chat as? Conversation.Direct
                if (current.screen != Screen.Directory && chat == null) return
                if (chat != null) push(Screen.Directory)
                current = current.copy(recipients = chat?.people.orEmpty().filterNot { it.id == client.me.id })
            }
            is Action.ToggleRecipient -> {
                val selected = current.recipients ?: return
                val person = action.person
                current = current.copy(recipients = when {
                    selected.any { it.id == person.id } -> selected.filterNot { it.id == person.id }
                    person in current.people && person.id != client.me.id && person.id !in current.mutedUsers -> selected + person
                    else -> selected
                })
            }
            Action.OpenGroup -> if (current.groupReady) {
                val chat = Conversation.Direct.of(current.recipients.orEmpty(), client.me)
                if ((history.lastOrNull()?.screen as? Screen.Thread)?.chat?.key == chat.key) dispatch(Action.Back)
                else dispatch(Action.Open(chat))
            }
            is Action.OpenUnread, is Action.NextUnread -> {
                if (!current.mutesLoaded) return
                val includeMuted = action is Action.OpenUnread && (current.screen as? Screen.Results)?.inbox == true &&
                    current.inboxFilter.topics == RecentTopics.All
                val visible = state.value
                val inbox = visible.inbox(client.me, includeMuted)
                val row = when (action) {
                    is Action.OpenUnread -> inbox?.conversations?.get(action.key) ?: visible.inboxPage().find { it.chat.key == action.key }
                    is Action.NextUnread -> inbox?.next(visible, action.kind)
                }
                if (row != null) {
                    val chat = row.chat
                    val muted = chat.visibility(current.policies, current.subscriptions) == TopicVisibility.Muted
                    if (muted && !includeMuted) return
                    if (chat is Conversation.Direct && chat.people.any { it.name == "#${it.id}" }) links.open(UnreadSelection(row))
                    else if (muted) push(Screen.Thread(chat, target = row.first))
                    else push(Screen.Thread(chat, firstUnread = true))
                }
            }
            is Action.Open -> {
                val fromFeed = current.screen is Screen.Timeline || current.screen is Screen.Results
                val hit = if (fromFeed && action.target != null) state.value.transcriptMessage(action.target) else null
                val page = if (hit != null && hit.conversation.key == action.chat.key && outbox.snapshot(Feed.Chat(action.chat)).isEmpty())
                    cache.around(hit, current) else null
                if (fromFeed) current = current.copy(feedAnchor = action.target)
                if (current.screen == Screen.Directory) show(Workspace(screen = Screen.Thread(action.chat)))
                else push(Screen.Thread(action.chat, action.target), matchPage = page)
            }
            is Action.Find -> {
                if (action.text.isBlank()) return
                val query = Search(action.text.trim(), action.scope)
                if (query.issue(preferences.state.value.featureLevel) != null) return
                // Refining a shared moving search must keep checking its audience on every page.
                val previous = current.screen as? Screen.Results
                val audience = previous?.sharedAudience?.takeIf {
                    query.followsMessage && query.terms.single { it.operator == "with" }.operand.toLong() ==
                        previous.query.terms.singleOrNull { it.operator == "with" }?.operand?.toLongOrNull()
                }
                val results = Screen.Results(query, sharedAudience = audience)
                if (current.screen is Screen.Results) show(Workspace(screen = results)) else push(results)
            }
            Action.Back -> if (current.reactionPicker != null) current = current.copy(reactionPicker = null)
                else history.removeLastOrNull()?.let(::show)
            Action.Refresh -> {
                previewRequest?.job?.cancel()
                cache.clearDirectories()
                directs.invalidatePeople()
                guests.refresh()
                if (current.screen != Screen.Directory) cache.invalidateMessages()
                groups.invalidate()
                emptyThreadWindow = false
                if (postingCheck != null) {
                    postingCheck = PostingCheck(client)
                    if (current.screen.channelContext != null) subscriptionsStale = true
                }
                checkPosting()
                load(reconcile = readingMessage != null)
            }
            Action.Older -> if (current.more && request?.isActive != true) load(Position.Before(current.messages.first().id))
            Action.Newer -> if (current.newer && request?.isActive != true) load(Position.After(current.messages.last().id))
            Action.Latest -> if (current.screen is Screen.Thread || current.screen is Screen.Timeline || current.screen is Screen.Results)
                load(Position.Latest)
            is Action.JumpBoundary -> {
                val screen = current.screen
                if (screen !is Screen.Thread && screen !is Screen.Timeline && (screen !is Screen.Results || screen.inbox)) return
                if (current.inspection != null || current.moving != null || lookup.state.value != null) return
                val edge = if (action.oldest) Position.Oldest else Position.Latest
                val missing = if (action.oldest) current.more else current.newer
                if (missing || current.messages.isEmpty() || current.loading) load(edge)
                else current = current.atAnchor(edge)
            }
            Action.FirstUnread -> if (current.screen is Screen.Thread || current.screen is Screen.Timeline) load(Position.FirstUnread)
            is Action.JumpToDate -> if (preferences.state.value.featureLevel >= 445 && (current.screen is Screen.Thread ||
                current.screen is Screen.Timeline || (current.screen as? Screen.Results)?.inbox == false)) load(Position.Date(action.at))
            is Action.Edit -> {
                val chat = (current.screen as? Screen.Thread)?.chat ?: return
                drafts.edit(chat, action.text, synchronize = preferences.state.value.syncComposer)
                current = current.copy(draft = action.text, sendProblem = drafts[chat.key]?.problem)
                if (action.text.isEmpty()) typing.stop()
            }
            is Action.Typing -> {
                if (action.editing != null) {
                    val target = current.editTarget(client.me.id) ?: return
                    if (target.id == action.editing && current.changing == null) typing.activity(TypingTarget(target.conversation, target.id))
                } else {
                    val chat = (current.screen as? Screen.Thread)?.chat ?: return
                    if (current.draft.isNotEmpty() && !chat.mutedDirect(current.mutedUsers) && canReply(chat)) typing.activity(TypingTarget(chat))
                }
            }
            Action.Send -> send()
            Action.DismissSendProblem -> {
                val key = (current.screen as? Screen.Thread)?.chat?.key ?: return
                drafts.dismiss(key)
                current = current.copy(sendProblem = null)
            }
            Action.SendLater -> {
                typing.stop()
                val chat = (current.screen as? Screen.Thread)?.chat ?: return
                if (!current.sending && current.draft.messageLength() in 1..savedFeatures().messageLimit && canReply(chat))
                    schedule.create(DeliveryTarget.Message(chat), current.draft)
            }
            is Action.Remind -> schedule.create(DeliveryTarget.Reminder(action.id))
            is Action.MoveMessage -> if (action.source.available(current))
                startMove(action.source.id, action.source.thread, action.source)
            is Action.MoveTopic -> if (current.topicDeletion() == action.review)
                startMove(action.review.anchor, action.review.thread)
            is Action.EditMove -> current.moving?.let {
                if (current.changing == null && !it.finding && action.move.messageId == it.move.messageId && action.move.from == it.move.from &&
                    (action.move.to.channel == it.move.from.channel || action.move.to.channel in it.channels))
                    current = current.copy(moving = it.copy(move = action.move, impact = null, deadline = it.deadline.takeIf { _ ->
                        it.move.range == action.move.range && it.move.to == action.move.to
                    }), problem = null)
            }
            Action.CancelMove -> if (current.changing == null) {
                inspection?.cancel()
                current = current.copy(moving = null, problem = null)
            }
            Action.ConfirmMove -> current.moving?.takeIf { !it.finding && it.deadline == null }?.let { changeTopic(it.move) }
            is Action.AcceptMove -> current.moving?.takeIf { it.impact == action.impact && !it.finding && it.deadline == null }
                ?.let { changeTopic(it.move, action.impact) }
            Action.ReviseMove -> if (current.changing == null) current = current.copy(moving = current.moving?.copy(impact = null), problem = null)
            is Action.ReviewRecentMove -> reviewRecentMove(action.editor)
            is Action.ReviewMove -> reviewMove(action.move)
            is Action.FollowMove -> if (current.moveReview == action.review && action.review.destination != null && !action.review.checking)
                reviewMove(action.review.move, action.review.destination, action.transfer)
            Action.CloseMoveReview -> {
                moveCheck?.cancel()
                current = current.copy(moveReview = null)
            }
            is Action.StayHere -> {
                val key = (current.screen as? Screen.Thread)?.chat?.key ?: return
                if (current.topicMoves[key] != action.move) return
                moveCheck?.cancel()
                forgetMove(key)
            }
            Action.ToggleResolved -> {
                val thread = (current.screen as? Screen.Thread)?.chat as? Conversation.Thread ?: return
                val id = current.messages.lastOrNull()?.id ?: return
                val target = thread.toggleResolved()
                if (thread.topic.isNotEmpty() && target.topic.isNotEmpty() && current.topicRules.canonical(target.topic) == target.topic)
                    changeTopic(Move(id, thread, target, MoveRange.EntireTopic))
            }
            is Action.DeleteTopic -> if (current.topicDeletion() == action.review) deleteChat(action.review.forVisit(current.visit))
            is Action.DeleteChat -> deleteChat(action.review)
            is Action.BrowseTopics -> if (current.screen is Screen.Home || current.topicBrowser != null)
                current = current.copy(topicBrowser = action.browser, topicFailure = null)
            is Action.SetVisibility -> setVisibility(action)
            is Action.ToggleTopicMute -> {
                val chat = action.chat
                if (!current.mutesLoaded || current.markingRange || current.inspection != null) return
                val sub = current.subscriptions[chat.channel.id]?.takeIf { it.channel == chat.channel } ?: return
                val before = current.topicSettings.entries[chat.key]
                val next = if (sub.options.muted) {
                    if (before?.visibility == TopicVisibility.Followed || before?.visibility == TopicVisibility.Unmuted)
                        TopicVisibility.Default else TopicVisibility.Unmuted
                } else if (before?.visibility == TopicVisibility.Muted) TopicVisibility.Default else TopicVisibility.Muted
                val opened = (current.screen as? Screen.Thread)?.chat == chat
                setVisibility(Action.SetVisibility(next, chat.takeUnless { opened }, before))
            }
            is Action.Seen -> if (!current.pausedForLink && lookup.state.value == null && reading.state.value.policy?.automatic(current.screen) == true)
                markRead(action.ids)
            is Action.ResumeReading -> if (current.pausedForLink && current.visit == action.visit && lookup.state.value == null &&
                reading.state.value.policy?.automatic(current.screen) == true) current = current.copy(pausedForLink = false)
            is Action.Read -> markRead(listOf(action.id), manual = true)
            is Action.MarkRange -> markRange(action)
            is Action.MarkUnreadFrom -> {
                val review = action.review
                fun valid() = lookup.state.value == null && current.unreadFrom(review.id, preferences.state.value.featureLevel) == review
                if (valid()) updateReadRange(review.feed, read = false, start = review.id, valid = ::valid)
            }
            is Action.ReadCounter -> {
                val target = action.review.target
                if (state.value.counterRead(target, preferences.state.value.featureLevel) == action.review)
                    updateReadRange(target, read = true, start = null)
            }
            is Action.ReadAtEnd -> {
                fun valid() = lookup.state.value == null && state.value.endRead(preferences.state.value.featureLevel) == action.review
                if (valid()) updateReadRange(action.review.target, read = true, start = null, valid = ::valid)
            }
            is Action.MarkListedUnread -> {
                val target = action.review.target
                fun valid() = state.value.listedUnread(target, preferences.state.value.featureLevel) == action.review
                if (valid()) updateReadRange(target, read = false, start = null, valid = ::valid)
            }
            is Action.ReadTopics -> {
                if (action.visit != current.visit || action.scope !in current.topicReads(preferences.state.value.featureLevel)) return
                updateReadRange(Feed.Results(action.scope.query), read = true, start = null)
            }
            is Action.Unstar -> unstar(action.review)
            is Action.Inspect -> inspect(action.id, action.detail, action.item)
            is Action.SelectMessages -> quotes.open(action.id, action.forward)
            is Action.QuoteRendered -> {
                val row = action.message
                if (!current.mutesLoaded || current.inspection != null || current.changing != null || row.id <= 0 ||
                    action.text.isBlank() || row.conversation.key in current.topicMoves) return
                val live = current.transcriptMessage(row.id) ?: return
                if (live.html != row.html || live.match != row.match || live.sender != row.sender || live.collapsed ||
                    live.sender.id in current.mutedUsers || live.conversation.key != row.conversation.key ||
                    live.conversation.mutedDirect(current.mutedUsers)) return
                val excerpt = MessageInfo.Source(action.text.literalExcerpt(), live.conversation.key)
                if (action.forward) quotes.open(row.id, true, excerpt)
                else inspect(row.id, Detail.Quote, null, excerpt)
            }
            is Action.QuoteSelection -> {
                val view = current.inspection?.takeIf { it === action.view && it.detail == Detail.Source } ?: return
                val info = view.info as? MessageInfo.Source ?: return
                if (action.start !in 0 until action.end || action.end > info.text.length) return
                val selection = info.text.substring(action.start, action.end).takeIf { it.isNotBlank() } ?: return
                val source = info.copy(text = selection)
                if (action.forward) quotes.open(view.id, true, source)
                else inspect(view.id, Detail.Quote, null, source)
            }
            Action.CloseInspection -> {
                if (current.inspection?.detail == Detail.Edit) uploads.close()
                editTools.close()
                calls.close()
                gifs.close()
                typing.stop()
                inspection?.cancel()
                current = current.copy(inspection = null)
            }
            is Action.PickReactions -> {
                if (action.id <= 0 || current.changing != null || current.markingRange || current.inspection != null ||
                    current.reactionPicker != null || offline.value || action.id in pending) return
                val message = current.transcriptMessage(action.id) ?: return
                current = current.copy(reactionPicker = ReactionPicker(ReactionTarget(message, current)))
            }
            is Action.CloseReactions -> if (current.reactionPicker?.target === action.target) current = current.copy(reactionPicker = null)
            is Action.ToggleReaction -> {
                val target = action.target
                if (current.reactionPicker?.target !== target || !target.available(current)) return
                val message = current.transcriptMessage(target.id) ?: return
                val mine = message.reactions.find { it.userId == client.me.id && it.emoji.sameReaction(action.emoji) }
                if (mine == null && action.emoji.type == "realm_emoji" &&
                    emoji.catalog.value.find(action.emoji)?.takeUnless { it.inactive }?.emoji != action.emoji) return
                changeMessage(target.id, MessageChange.React(mine?.emoji ?: action.emoji, mine == null))
            }
            is Action.ChangeMessage -> changeMessage(action.id, action.change)
            is Action.ClearContent -> {
                val view = action.review
                val original = (view.info as? MessageInfo.Source)?.text ?: return
                if (current.inspection === view && view.edit?.text?.messageLength() == 0)
                    changeMessage(view.id, MessageChange.Edit(original, ""), clearing = true)
            }
            Action.DismissError -> current = current.copy(problem = null)
        }
        if (filter) rememberPlace()
    }

    val playgrounds = Playgrounds()

    private var refreshAfterNotification: (() -> Unit)? = null

    /** The notification used its own client. Leave drafts and navigation untouched;
     * the live queue supplies authoritative unread counts, including partial reads. */
    fun notificationChanged() {
        cache.invalidateMessages()
        if (cache.queue != null && (current.feed != null || current.screen is Screen.Topics)) refreshAfterNotification?.invoke()
    }

    fun startRefreshing() = scope.launch {
        val generation = ++refreshGeneration
        draftWatcher?.cancel()
        draftSync.connect(null)
        val syncing = launch { draftSync.watch() }.also { draftWatcher = it }
        var deferredRefresh: Job? = null
        var waitingFor: Job? = null
        var replace = false
        var deferredSearch: List<MessageUpdate>? = null
        fun refreshHistory(reconcile: Boolean, searchChanges: List<MessageUpdate>?) {
            // A search or mixed batch needs another snapshot. Coalesce those reads
            // behind the current page without suspending the event queue itself.
            val page = request?.takeIf { it.isActive }
            if (page == null) {
                val combined = if (current.isCombined && !awaitingCombinedDelivery())
                    cache.combined(current, reading.state.value.options?.landing) else null
                if (combined != null) current = combined
                else if (!restoreInbox()) load(silent = true, reconcile = reconcile, searchChanges = searchChanges)
                return
            }
            if (waitingFor === page && deferredRefresh?.isActive == true) {
                replace = replace || reconcile
                deferredSearch = deferredSearch?.let { prior ->
                    if (searchChanges != null && prior.size + searchChanges.size <= historyPageSize) prior + searchChanges else null
                }
                return
            }
            deferredRefresh?.cancel()
            waitingFor = page
            replace = reconcile
            deferredSearch = searchChanges?.takeIf { it.size <= historyPageSize }
            val visit = current.visit
            deferredRefresh = launch {
                page.join()
                waitingFor = null
                val candidates = deferredSearch
                deferredSearch = null
                if (request === page && current.visit == visit && generation == refreshGeneration && !page.isCancelled)
                    load(silent = true, reconcile = replace, searchChanges = candidates?.takeIf { it.hasRevisions() })
            }
        }
        // Use the queue's existing coalescing when the notification races a page load.
        refreshAfterNotification = { refreshHistory(true, null) }
        typing.reset()
        availability.reset()
        client.changes().onCompletion {
            syncing.cancel()
            deferredRefresh?.cancel()
            if (refreshGeneration == generation) {
                if (current.reactionPicker != null) current = current.copy(reactionPicker = null)
                cancelResume()
                refreshAfterNotification = null
                draftSync.connect(null)
                library.cancelDraftSelection()
                previewRequest?.job?.cancel()
                cache.clear()
                preferences.disconnect()
                profiles.directoryChanged(setOf(Change.Disconnected))
                guests.apply(setOf(Change.Disconnected))
                emoji.apply(setOf(Change.Disconnected))
                composer.forgetPreview()
                editTools.forgetPreview()
                searchSuggestions.apply(setOf(Change.Disconnected))
                directs.apply(setOf(Change.Disconnected))
                conversationSearch.sync()
                groups.disconnect()
                profiles.apply(setOf(Change.Disconnected))
                playgrounds.apply(setOf(Change.Disconnected))
                gifs.apply(setOf(Change.Disconnected))
                updateSavedComposers(setOf(Change.Disconnected))
                pushDevices.close()
                organization.usage.close()
                organization.deactivation.invalidate()
                cloudConversion?.disconnect()
                organization.reset.invalidate()
                offlineHistory.disconnect()
                typing.reset()
                availability.reset()
            }
        }.collect { batch ->
            if (generation != refreshGeneration) return@collect
            cloudConversion?.apply(batch)
            val changes = resolveUpdates(batch)
            if (generation != refreshGeneration) return@collect
            cache.invalidate(changes)
            guests.apply(changes)
            directs.apply(changes)
            previewRequest?.takeIf { it.revision != cache.revision }?.job?.cancel()
            if (Change.Disconnected in changes) {
                cancelResume()
                launching.value = null
            }
            if (Change.AccessDenied in changes) {
                emojiFrequency.clear()
                pending.revokeReactions()
                current = current.copy(reactionPicker = null)
                dismissPreview()
                links.cancel()
                dismissLinkedDialog()
                invitations.close()
                organization.close()
                profiles.close()
                if (channels.linked) channels.close()
                canBookmark = false
                bookmarks?.remember(null, immediate = true)
                users.close()
                groups.close()
            }
            if (Change.AccessDenied in changes) uploads.close()
            else if (Change.Registered in changes || Change.Uploads in changes) uploads.invalidate()
            val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items
            val arrivals = updates.orEmpty().filterIsInstance<MessageUpdate.New>()
            val revised = updates.orEmpty().hasRevisions()
            if (Change.Registered in changes || Change.AccessDenied in changes) current = current.copy(reactivatedChannels = emptySet())
            // Delivery is independent of page loading. Release the next send before a
            // slow GET can let a dropped POST response restore an already accepted draft.
            val deliveries = arrivals + changes.filterIsInstance<Change.Delivered>().map { it.receipt }
            val confirmed = deliveries.filter {
                it.message.sender.id == client.me.id && outbox.confirm(it)
            }
            if (Change.Registered in changes || Change.AccessDenied in changes) pending.confirmedReads.clear()
            if (Change.AccessDenied in changes || Change.Channels in changes || changes.any { it is Change.TopicMoves }) {
                outbox.clearDelivered()
                publish()
            }
            if (Change.Registered in changes) links.topics.clear()
            changes.filterIsInstance<Change.MessageLinks>().forEach {
                if (outbox.changed(it.updates)) publish()
                pending.relocated(it.updates)
                links.topics.apply(it.updates)
                if (updates == null) {
                    // A mixed, incomplete batch still revokes access immediately,
                    // even if the replacement GET fails or returns out of order.
                    val removed = it.updates.filter { link -> link.deleted || link.channel != null || link.topic != null }
                        .flatMapTo(mutableSetOf()) { link -> link.ids }
                    if (removed.isNotEmpty()) {
                        val evict = listOf(MessageUpdate.Delete(removed))
                        pending.receive(evict)
                        pageChanges?.receive(evict)
                        updateCache(evict)
                        current = current.withRevisions(current.messages.updated(Feed.Recent, evict, false))
                    }
                }
            }
            for (arrival in confirmed) reflectSend(arrival.message.conversation.key, arrival.message.id)
            changes.filterIsInstance<Change.TopicMoves>().forEach { applyMoves(it.moves) }
            typing.apply(changes)
            availability.apply(changes)
            account.apply(changes)
            users.apply(changes)
            defaults.apply(changes)
            invitations.apply(changes)
            playgrounds.apply(changes)
            gifs.apply(changes)
            composer.apply(changes)
            editTools.apply(changes)
            profiles.apply(changes)
            val policy = changes.filterIsInstance<Change.MessageRules>().singleOrNull()?.policy
            val subscriptions = changes.filterIsInstance<Change.Subscriptions>().singleOrNull()
            val directChanged = policy != null && policy.direct != current.messageRules.direct
            val postingChanged = directChanged || subscriptions != null || Change.Registered in changes || Change.Groups in changes ||
                Change.AccountChanged in changes || Change.People in changes || Change.Channels in changes
            if (postingChanged) {
                if (subscriptions != null) {
                    subscriptionsStale = false
                    current = current.copy(subscriptions = subscriptions.items.associateBy { it.channel.id })
                } else if (Change.Channels in changes || Change.Registered in changes) subscriptionsStale = true
                if (directChanged || subscriptions != null || postingCheck != null || subscriptionsStale) postingCheck = PostingCheck(client)
            }
            for (arrival in deliveries) noteChannelActivity(arrival.message.conversation)
            if (policy != null || postingChanged || changes.any { it is Change.UserPolicy }) {
                val next = policy ?: if (Change.Registered in changes) MessagePolicy() else current.messageRules
                val detail = current.inspection?.detail
                if (detail == Detail.History && next.history != current.messageRules.history || detail == Detail.Readers && !next.receipts)
                    dispatch(Action.CloseInspection)
                if (detail == Detail.Edit && next != current.messageRules) typing.stop()
                current = current.copy(messageRules = next, permissionVersion = current.permissionVersion + 1)
            }
            if (postingChanged) checkPosting()
            val rules = changes.filterIsInstance<Change.Topics>().singleOrNull()?.rules
            if (rules != null || Change.Registered in changes) current = current.copy(topicRules = rules ?: TopicRules())
            val previews = changes.filterIsInstance<Change.Previews>().singleOrNull()
            if (previews != null || Change.Registered in changes) current = current.copy(previews = previews ?: Change.Previews())
            if (Change.Registered in changes) current = current.copy(canHideLinkPreviews = Change.CanHideLinkPreviews in changes,
                uploadLimitMiB = changes.filterIsInstance<Change.UploadLimit>().singleOrNull()?.maxMiB)
            val avatar = changes.filterIsInstance<Change.AvatarSettings>().singleOrNull()
            val provider = changes.filterIsInstance<Change.Calls>().singleOrNull()
            if (provider != null || Change.Registered in changes) calls.configure(provider?.options)
            if (avatar != null || Change.Registered in changes) profiles.configure(avatar)
            changes.filterIsInstance<Change.Views>().singleOrNull()?.let(views::apply)
            changes.filterIsInstance<Change.Folders>().singleOrNull()?.let(folders::apply)
            val settingsChange = changes.filterIsInstance<Change.Preferences>().singleOrNull()
            if (settingsChange != null) preferences.apply(settingsChange, Change.Registered in changes)
            else if (Change.Registered in changes) preferences.apply(Change.Preferences(emptyMap(),
                featureLevel = changes.filterIsInstance<Change.UserPolicy>().singleOrNull()?.level ?: 0), replace = true)
            if (cache.queue == null) preferences.disconnect()
            draftSync.connect(cache.queue)
            if (Change.Saved(CollectionKind.Drafts) in changes) draftSync.refresh()
            pushDevices.apply(changes)
            changes.filterIsInstance<Change.Alerts>().singleOrNull()?.let { alerts.apply(it.words) }
            emoji.apply(changes)
            val moderation = changes.filterIsInstance<Change.Moderation>().singleOrNull()
            val settings = changes.filterIsInstance<Change.GroupSettings>().singleOrNull()
            if (settings != null || Change.Registered in changes) groups.configure(settings)
            if (Change.Disconnected in changes || Change.AccessDenied in changes) groups.disconnect()
            else if (Change.Registered in changes || Change.Groups in changes || Change.People in changes ||
                Change.AccountChanged in changes || Change.ProfileFields in changes || Change.Channels in changes ||
                subscriptions != null || settings != null || changes.any { it is Change.DeliveryEmails }) groups.invalidate()
            if (moderation != null || Change.Registered in changes) reports.configure(moderation?.types.orEmpty())
            val muted = changes.filterIsInstance<Change.MutedUsers>().singleOrNull()
            if (Change.Registered in changes) canBookmark = muted != null && cache.queue != null
            val unreads = changes.filterIsInstance<Change.Unreads>().singleOrNull()
            // Settle read actions before a late HTTP success can overwrite a newer event.
            val readFlags = updates?.filterIsInstance<MessageUpdate.Flags>()?.filter { it.flag == MessageUpdate.Flag.Read }
                ?: changes.filterIsInstance<Change.ReadFlags>().singleOrNull()?.items.orEmpty()
            changes.alertRemoval(readFlags, updates, unreads)?.let(clearAlerts)
            pending.receive(updates ?: readFlags)
            if (updates == null && readFlags.isNotEmpty()) {
                pageChanges?.receive(readFlags)
                updateCache(readFlags)
            }
            if (Change.Registered in changes || unreads != null || readFlags.isNotEmpty()) {
                val counts = if (unreads != null) pending.confirmedReads.reconcile(unreads) else current.unreads.takeUnless { Change.Registered in changes }
                val rows = if (revised) current.messages else current.messages.updated(Feed.Recent, readFlags, tail = false)
                current = current.copy(unreads = counts, messages = rows)
            }
            val stars = changes.filterIsInstance<Change.StarCount>().singleOrNull()
            if (Change.Registered in changes || stars != null) {
                pending.receiveStars(updates)
                current = current.copy(starCount = stars?.count)
            }
            if (Change.Registered in changes || Change.People in changes) {
                names?.cancel()
                transcriptPeople.invalidate()
                current = current.copy(inboxPeople = emptyMap())
            }
            if (muted != null) mutes.apply(muted.ids)
            else if (Change.Registered in changes && !current.mutesLoaded) mutes.apply(emptySet())
            profiles.directoryChanged(changes)
            changes.filterIsInstance<Change.DeliveryEmails>().singleOrNull()?.let { profiles.emails(it.updates) }
            channels.apply(changes)
            groups.assignments.apply(changes)
            organization.apply(changes)
            quotes.apply(changes)
            lookup.apply(changes)
            offline.value = Change.Disconnected in changes
            if (current.screen == Screen.Directory && Change.AccessDenied in changes) {
                request?.cancel()
                current = current.copy(people = emptyList(), recipients = null, loading = false, problem = Problem.Forbidden)
            }
            updateSavedComposers(changes)
            if (offline.value) {
                deferredRefresh?.cancel()
                conversationSearch.sync()
                searchSuggestions.apply(changes)
                offlineHistory.apply(changes, current)
                return@collect
            }
            if (changes.all { it is Change.Typing || it is Change.PrivacySettings || it is Change.Online || it is Change.Statuses }) return@collect
            library.apply(changes)
            schedule.apply(changes)
            if (Change.Registered in changes || changes.any { it is Change.Visibility }) {
                val base = if (Change.Registered in changes) TopicSettings() else current.topicSettings
                val updates = changes.filterIsInstance<Change.Visibility>().flatMap { it.topics }
                if (Change.Registered in changes || updates.any { it.key == pending.topic?.key }) pending.topic = null
                current = current.copy(topicSettings = base.apply(updates))
            }
            offlineHistory.apply(changes, current)
            val feed = current.feed
            val completeWindow = !current.more && !current.newer
            var incremental = updates != null && feed != null && (feed !is Feed.Results || current.isCombined && revised) && current.problem == null
            if (updates != null) {
                val resolved = if (arrivals.isEmpty()) updates else updates.resolveArrivals(current.subscriptions)
                pageChanges?.receive(resolved)
                updateCache(resolved)
                if (arrivals.isNotEmpty() && !updates.changesTopics()) receiveTopics(arrivals)
                if (!current.newer && current.problem == null) outbox.rendered(arrivals)
                if (incremental || revised && feed != null) {
                    // Already applied reads to existing messages above. Replay them in
                    // order when a new message can also be marked read in this batch.
                    val live = if (arrivals.isEmpty() && !revised && readFlags.isNotEmpty())
                        resolved.filterNot { it is MessageUpdate.Flags && it.flag == MessageUpdate.Flag.Read } else resolved
                    val activeFeed = requireNotNull(feed)
                    val rows = current.messages.updated(activeFeed, live, !current.newer, !current.more,
                        current.takeIf { it.isCombined }) { _, _ -> incremental = false }
                    if (revised) {
                        if (rows.isEmpty() && (current.more || current.newer) || activeFeed.needsDestination(updates) ||
                            current.isCombined && arrivals.any { current.inHome(it.message.conversation) == null }) incremental = false
                        if (rows !== current.messages) current = current.withRevisions(rows) else publish()
                        if (current.screen is Screen.Thread && emptyThreadWindow != rows.isEmpty()) {
                            emptyThreadWindow = rows.isEmpty()
                            if (postingUsesTopicList || current.posting == PostingIssue.RepliesOnly) checkPosting()
                        }
                        val changed = resolved.mapNotNull { when (it) {
                            is MessageUpdate.Edit -> it.id
                            is MessageUpdate.New -> it.message.id
                            else -> null
                        } }.distinct().mapNotNull { rows.messageById(it) ?: cache.message(it) }
                        if (changed.isNotEmpty()) links.topics.load { Page(changed, false) }
                    } else {
                        if (rows !== current.messages) current = current.copy(messages = rows) else publish()
                        if (arrivals.isNotEmpty()) links.topics.load { Page(arrivals.map { it.message }, false) }
                    }
                }
            }
            searchSuggestions.apply(changes)
            conversationSearch.sync()
            val thread = current.screen as? Screen.Thread
            if (thread != null && current.newer && confirmed.any { it.message.conversation.key == thread.chat.key }) dispatch(Action.Latest)
            // Only the first registration can choose the initial view. A delayed response must
            // never replace navigation or a search the user has already started.
            val preview = launching.value
            val saved = pendingPlace
            if (saved != null && awaitingHome && preview?.navigated != true && Change.Registered in changes) {
                cancelResume()
                restartingFeed = launch(start = CoroutineStart.LAZY) { resumeFeed(saved, preview) }
                restartingFeed?.start()
                return@collect
            } else if (preview != null && Change.Registered in changes) {
                awaitingHome = false
                pendingPlace = null
                launch { resumeReading(preview) }
            } else if (awaitingHome && Change.Registered in changes) {
                awaitingHome = false
                if (preferences.state.value.home?.view in listOf(BuiltInView.Inbox, BuiltInView.Feed)) {
                    goHome()
                    return@collect
                }
            }
            val inspected = current.inspection
            if (inspected != null && (revised || changes.any { it is Change.MessageLinks }) &&
                current.messages.messageById(inspected.id) == null) {
                if (inspected.edit != null) interruptedEdits[inspected.id] = inspected
                dispatch(Action.CloseInspection)
            }
            if (current.topicIssue((current.screen as? Screen.Thread)?.chat) != null) typing.stop()
            stopInvalidEdit()
            // A server-side narrow may gain older messages when a topic becomes visible.
            val visibilityChanged = changes.any { it is Change.Visibility } && (current.feed as? Feed.Results)?.query?.terms?.any {
                it.operator == "in" && it.operand == "home" || it.operator == "is" && it.operand in setOf("muted", "followed")
            } == true
            val topicUrlsChanged = current.feed != null && changes.any { it is Change.Linkifiers }
            val changed = !incremental && (revised || Change.History in changes || Change.NewMessage in changes) || visibilityChanged || topicUrlsChanged ||
                (current.screen as? Screen.Results)?.inbox == true && (Change.People in changes || unreads != null)
            val relevant = when (current.screen) {
                is Screen.Topics -> Change.Channels in changes || updates?.changesTopics() == true || (updates == null || current.problem != null) && changed
                Screen.Directory -> {
                    if (Change.AccessDenied in changes) return@collect
                    if (changes.affectDirectory()) {
                        current = current.copy(people = emptyList())
                        load()
                    }
                    return@collect
                }
                else -> if (current.feed == null) Change.Channels in changes else changed || Change.Channels in changes
            }
            if (Change.Registered in changes || relevant) {
                val reset = Change.Registered in changes || Change.Channels in changes || visibilityChanged || topicUrlsChanged
                refreshHistory(reset || Change.History in changes, updates?.takeIf {
                    !reset && current.screen is Screen.Results && (current.messages.isNotEmpty() || !revised || completeWindow)
                })
            }
        }
    }

    private fun push(screen: Screen, returnReminder: Long? = null, returnUploads: UploadView? = null, pausedForLink: Boolean = false,
                     matchPage: Page? = null) {
        history.addLast(current.copy(unreads = null, inboxPeople = emptyMap(), topicSettings = TopicSettings(), topicFailure = null,
            topicMoves = emptyMap(), moveReview = null, inspection = null, outgoing = emptyList(), draft = "",
            returnReminder = returnReminder, returnUploads = returnUploads))
        show(Workspace(screen = screen, pausedForLink = pausedForLink), matchPage)
    }

    private val Workspace.isCombined get() = screen is Screen.Timeline && screen.combined

    // A filtered timeline cannot settle a send. Until the echo, require a fresh
    // page here too, without using it to acknowledge an absent message.
    private fun awaitingCombinedDelivery() = outbox.snapshot(Feed.Recent).isNotEmpty()

    private fun show(next: Workspace, matchPage: Page? = null, restarting: Boolean = false) {
        dismissPreview()
        val thread = next.screen as? Screen.Thread
        if (thread == null || thread.target != null || thread.chat.key != previewRequest?.chat?.key)
            previewRequest?.job?.cancel()
        request?.cancel()
        readingMessage = next.feedAnchor.takeIf { restarting }
        visibleMessage = readingMessage
        visibleOffset = if (restarting) next.feedOffset ?: 0 else 0
        listPosition = next.browserPosition
        pageChanges = null
        topicChanges = null
        awaitingHome = false
        emptyThreadWindow = false
        broadcasts.close()
        audience.show(null)
        moveCheck?.cancel()
        names?.cancel()
        transcriptPeople.show(emptySet())
        searchSuggestions.show(null)
        conversationSearch.close()
        directs.close()
        lookup.close()
        quotes.close()
        links.cancel()
        typing.stop()
        reports.close()
        downloads.close()
        uploads.close()
        calls.close()
        gifs.close()
        profiles.close()
        account.close()
        users.close()
        groups.navigate(cache.queue != null)
        emoji.close()
        inspection?.cancel()
        channels.close()
        organization.close()
        invitations.close()
        composer.close()
        editTools.close()
        library.close()
        schedule.close()
        val key = (next.screen as? Screen.Thread)?.chat?.key
        val draft = drafts[key]?.takeUnless { it.sending }
        current = next.copy(draft = draft?.text.orEmpty(), sending = drafts.sending(key), sendProblem = draft?.problem, sentId = null, problem = null,
            feedOffset = next.feedOffset.takeIf { restarting },
            returnReminder = null, returnUploads = null, visit = current.visit + 1, browsingDrafts = false, linkedDialog = null,
            inspection = null, reactionPicker = null, moving = null, moveReview = null, topicMoves = current.topicMoves,
            changing = current.changing, topicSettings = current.topicSettings,
            deletingTopic = current.deletingTopic,
            markingRange = current.markingRange, subscriptions = current.subscriptions, topicRules = current.topicRules,
            reactivatedChannels = current.reactivatedChannels,
            canHideLinkPreviews = current.canHideLinkPreviews, previews = current.previews, uploadLimitMiB = current.uploadLimitMiB,
            messageRules = current.messageRules, permissionVersion = current.permissionVersion,
            recentFilter = if (restarting) next.recentFilter else current.recentFilter,
            unreads = current.unreads, starCount = current.starCount, inboxPeople = current.inboxPeople,
            mutedUsers = current.mutedUsers, mutesLoaded = current.mutesLoaded, verifiedEmptyDirect = false)
        val landing = reading.state.value.options?.landing
        val unread = if (thread != null && thread.target == null && current.messages.isEmpty() && current.jump == 0L &&
            (thread.firstUnread || landing?.position(thread) == Position.FirstUnread)) cache.unreadPreview(thread.chat, current) else null
        val restored = when {
            matchPage != null -> current.copy(messages = matchPage.messages, more = !matchPage.oldest, newer = restarting && !matchPage.newest,
                historyLimited = matchPage.historyLimited, loading = false)
            current.isCombined && awaitingCombinedDelivery() -> null
            current.feed?.let { outbox.snapshot(it).isNotEmpty() } == true -> null
            unread != null -> current.merge(unread, Position.FirstUnread, reconcile = true)
                .atAnchor(Position.FirstUnread, unread.anchor).copy(loading = false)
            else -> cache.restore(current, landing, next.visit)
        }
        if (restored != null) {
            current = if (restored.messages === current.messages) restored else restored.withChannelPrivacy()
            emptyThreadWindow = restored.screen is Screen.Thread && restored.messages.isEmpty()
        } else if (current.messages.isEmpty()) current = current.copy(messages = cache.preview(current, landing).withChannelPrivacy(current.subscriptions))
        checkPosting()
        if (restored == null || subscriptionsStale && current.screen == Screen.Home(Tab.Channels)) {
            if (!restoreInbox()) load(reconcile = next.messages.isEmpty() && current.messages.isNotEmpty() ||
                current.screen is Screen.Home && current.messages.size in (historyPageSize + 1)..999)
        }
        next.returnReminder?.let { schedule.open(ScheduleKind.Reminders, it) }
        next.returnUploads?.let(uploads::open)
        rememberPlace()
    }

    private fun restoreInbox(): Boolean {
        val messages = cache.inboxMessages(current)?.withChannelPrivacy(current.subscriptions) ?: return false
        // Switching All topics can supersede an in-flight request for the previous scope.
        request?.cancel()
        pageChanges = null
        current = current.copy(messages = messages, more = false, historyLimited = false, loading = false, problem = null)
        resolveInboxNames()
        return true
    }

    /** Most names come from the preview page. Resolve only missing DM participants, independently
     * of message loading so an unavailable directory cannot block access to the Inbox. */
    private fun resolveInboxNames() {
        names?.cancel()
        val rows = current.unreads?.rows ?: return
        val people = current.inboxPeople.toMutableMap()
        for (message in current.messages) {
            val direct = message.conversation as? Conversation.Direct ?: continue
            direct.people.forEach { people[it.id] = it }
        }
        current = current.copy(inboxPeople = people)
        val missing = rows.flatMap { (it.chat as? Conversation.Direct)?.people.orEmpty() }
            .mapTo(mutableSetOf()) { it.id } - people.keys - current.mutedUsers - client.me.id
        if (missing.isEmpty()) return
        names = scope.launch {
            try {
                val resolved = guests.peopleById(missing).associateBy { it.id }
                ensureActive()
                current = current.copy(inboxPeople = current.inboxPeople + resolved)
            } catch (_: ChatFailure) {
                // Keep numeric identities. Opening the DM resolves its exact audience again.
            }
        }
    }

    private fun load(pagePosition: Position? = null, silent: Boolean = false, reconcile: Boolean = false,
                     searchChanges: List<MessageUpdate>? = null) {
        val search = searchChanges?.takeIf { current.screen is Screen.Results && request?.isActive != true &&
            !current.loading && current.problem == null && cache.queue != null }
        request?.cancel()
        val started = cache.revision
        val membership = current.takeIf { it.isCombined && !awaitingCombinedDelivery() }
        val screen = current.screen
        val feed = current.feed
        val target = (screen as? Screen.Thread)?.target
        val preparing = previewRequest?.takeIf { feed is Feed.Chat && feed.conversation.key == it.chat.key && it.revision == started }
        // The first visit can suspend on device preferences before issuing the GET.
        // Start recording now so even a lagging response includes those arrivals.
        val writes = feed?.let { PageChanges() }
        val activity = if (screen is Screen.Topics) TopicActivity() else null
        pageChanges = writes
        topicChanges = activity
        current = current.copy(loading = !silent, problem = current.problem?.takeIf { silent &&
            (it == Problem.Unsubscribed || it == Problem.TopicDeletion || it == Problem.ChatDeletion || it == Problem.Unstar ||
                current.inspection?.detail == Detail.Edit) })
        request = scope.launch {
            try {
                when {
                    feed != null -> {
                        if (search != null && screen is Screen.Results) {
                            val changed = try {
                                current.updatedSearch(client, search)
                            } catch (e: ChatFailure) {
                                if (e.problem == Problem.Credentials || e.problem == Problem.Forbidden) throw e
                                null
                            }
                            ensureActive()
                            if (changed != null && cache.revision == started) {
                                val page = Page(changed, !current.more, !current.newer)
                                screen.checkAudience(page, client.me.id, current.mutedUsers)
                                val added = changed.filter { current.messages.messageById(it.id) == null }
                                if (added.isNotEmpty()) links.topics.load { Page(added, false) }
                                val rows = requireNotNull(writes).apply(page, feed, Position.Latest).messages
                                if (added.isNotEmpty()) emojiFrequency.record(added.mapNotNull { rows.messageById(it.id) })
                                current = current.withRevisions(rows.withChannelPrivacy(current.subscriptions))
                                stopInvalidEdit()
                                return@launch
                            }
                        }
                        val visible = if (pagePosition == null && reconcile && (screen is Screen.Thread || screen is Screen.Timeline ||
                            screen is Screen.Results && !screen.inbox)) readingMessage?.let(current::transcriptMessage) else null
                        val searchPosition = if (current.messages.isEmpty() && current.jump == 0L && pagePosition == null)
                            (screen as? Screen.Results)?.query?.initialPosition() else null
                        val position = pagePosition ?: when {
                            searchPosition != null -> searchPosition
                            current.messages.isEmpty() && target != null && current.jump == 0L -> Position.Around(target)
                            current.messages.isEmpty() && current.jump == 0L && (screen is Screen.Thread && screen.firstUnread ||
                                screen is Screen.Timeline && screen.direct) -> Position.FirstUnread
                            current.messages.isEmpty() && current.jump == 0L && (screen is Screen.Thread || screen is Screen.Timeline) ->
                                reading.initialPosition(screen)
                            visible != null -> Position.Around(visible.id)
                            current.newer -> Position.Around(current.messages[current.messages.size / 2].id)
                            else -> Position.Latest
                        }
                        val limit = if (reconcile || position is Position.Around) current.messages.size.coerceIn(historyPageSize, 999) else historyPageSize
                        val receive = if (feed == Feed.Recent && position == Position.Latest) offlineHistory.receiver() else null
                        val receipts = outbox.snapshot(feed)
                        val pending = preparing?.takeIf { position == it.position && receipts.isEmpty() }
                        pending?.job?.join()
                        val cached = when {
                            receipts.isNotEmpty() || started != cache.revision -> null
                            pending != null && position == Position.FirstUnread -> cache.unreadPreview(pending.chat, current)
                            pending != null -> cache.latest(feed)
                            else -> cache.adjacent(feed, position, limit)
                        }
                        val snapshot = cached ?: links.topics.load {
                            val page = fetchPage(feed, position, limit, reuse = receipts.isEmpty() && started == cache.revision)
                            if (screen is Screen.Results) screen.checkAudience(page, client.me.id, current.mutedUsers)
                            page
                        }
                        val received = requireNotNull(writes).apply(snapshot, feed, position, current.takeIf { it.isCombined })
                        if (writes.incomplete && (feed !is Feed.Results || current.isCombined)) {
                            // The page lost its pagination boundary, or the destination
                            // needs rows which the event could not supply.
                            load(pagePosition, silent, reconcile)
                            return@launch
                        }
                        val page = received.copy(messages = received.messages.withChannelPrivacy(current.subscriptions))
                        if (cached == null) emojiFrequency.record(page.messages)
                        if (position == Position.Latest && page.newest) outbox.reconcile(receipts, page)
                        receive?.invoke(page)
                        val jump = searchPosition != null || position is Position.Date || position == Position.FirstUnread ||
                            pagePosition == Position.Latest || pagePosition == Position.Oldest
                        val updated = current.merge(page, position, reconcile || jump)
                        current = if (jump) updated.atAnchor(position, page.anchor) else updated
                        // PageChanges cannot replay new rows into a server narrow. A
                        // deferred refresh will supply a new snapshot after arrivals.
                        if (membership != null && position == Position.Latest && current.jump == 0L && current.feedAnchor == null &&
                            membership.topicSettings === current.topicSettings && membership.subscriptions === current.subscriptions &&
                            writes.updates.none { it is MessageUpdate.New } && !awaitingCombinedDelivery()) {
                            cache.rememberCombined(current, page, started)
                        }
                        if (screen is Screen.Thread && screen.chat is Conversation.Direct) {
                            current = current.copy(verifiedEmptyDirect = page.provesEmpty())
                        }
                        if (screen is Screen.Thread && screen.chat is Conversation.Thread) {
                            // An empty anchored window (or a plan boundary) isn't proof that a topic is new.
                            emptyThreadWindow = current.messages.isEmpty()
                            if (postingUsesTopicList || emptyThreadWindow && current.posting == PostingIssue.RepliesOnly) checkPosting()
                        }
                        if (current.postingIssue((screen as? Screen.Thread)?.chat) != null && current.inspection?.detail != Detail.Edit) typing.stop()
                        stopInvalidEdit()
                        if (screen is Screen.Results && screen.inbox) resolveInboxNames()
                    }
                    screen is Screen.Topics -> {
                        val topics = client.topics(screen.channel)
                        ensureActive()
                        current = current.copy(topics = requireNotNull(activity).merge(topics))
                    }
                    screen == Screen.Directory -> {
                        val people = cache.directory.load(client)
                        ensureActive()
                        val recipients = current.recipients?.let { selected ->
                            val byId = people.associateBy(Person::id)
                            selected.map { byId[it.id] ?: it }
                        }
                        current = current.copy(people = people, recipients = recipients)
                    }
                    else -> {
                        val previous = postingCheck
                        val subscriptions = client.subscriptions().associateBy { it.channel.id }
                        ensureActive()
                        if (previous === postingCheck) {
                            subscriptionsStale = false
                            postingCheck = PostingCheck(client)
                            current = current.copy(subscriptions = subscriptions)
                        }
                    }
                }
                current = current.copy(loading = false)
                // Reopen a lagging window against the server until it has caught up
                // with our sends, even if another view receives the final row first.
                if (feed == null || outbox.snapshot(feed).isEmpty()) cache.remember(current, started)
                if (bookmarks != null && pagePosition == null && !silent) rememberPlace()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                val problem = current.problem?.takeIf { it == Problem.TopicDeletion || it == Problem.ChatDeletion || it == Problem.Unstar }
                    ?: (e as? ChatFailure)?.problem ?: Problem.Server
                if (problem == Problem.Credentials || problem == Problem.Forbidden || problem == Problem.MissingChannel) {
                    cache.clear()
                    preferences.disconnect()
                    profiles.directoryChanged(setOf(Change.Disconnected))
                    guests.apply(setOf(Change.AccessDenied))
                    emoji.clearCreators()
                    groups.disconnect()
                    outbox.clearDelivered()
                }
                if (e is ChatFailure && (e.problem == Problem.Credentials || feed == Feed.Recent && e.problem == Problem.Forbidden)) {
                    emojiFrequency.clear()
                    dismissPreview()
                    canBookmark = false
                    bookmarks?.remember(null, immediate = true)
                    offlineHistory.disconnect(denied = true)
                }
                current = current.copy(loading = false, problem = problem)
            } finally {
                if (pageChanges === writes) pageChanges = null
                if (topicChanges === activity) topicChanges = null
            }
        }
    }

    // A computed anchor can be a sentinel past the end, or a row concealed by a local mute.
    private fun Workspace.atAnchor(position: Position, anchor: Long? = null): Workspace {
        val rows = transcriptMessages()
        val id = when (position) {
            is Position.Around -> position.id
            Position.Oldest -> rows.firstOrNull()?.id
            is Position.Date -> anchor ?: rows.firstOrNull { it.timestamp >= position.at }?.id
            Position.FirstUnread -> anchor ?: rows.firstOrNull { it.unread }?.id
            else -> null
        }
        return copy(feedAnchor = id?.let { rows.firstOrNull { row -> row.id >= it }?.id }, jump = jump + 1, sentId = null)
    }

    private fun Workspace.merge(page: Page, position: Position, reconcile: Boolean): Workspace {
        val before = !page.oldest && page.messages.isNotEmpty()
        val after = !page.newest && page.messages.isNotEmpty()
        // The plan boundary belongs to the oldest loaded page, even across a live tail refresh.
        val limited = page.oldest && page.historyLimited
        if (position is Position.Before) return copy(messages = (page.messages + messages).distinctBy { it.id }, more = before, historyLimited = limited)
        if (position is Position.After) return copy(messages = (messages + page.messages).distinctBy { it.id }, newer = after)
        if (position is Position.Around || reconcile) return copy(messages = page.messages, more = before, newer = after, historyLimited = limited)
        val first = page.messages.firstOrNull()?.id
        val overlap = first?.let { id -> messages.binarySearchBy(id) { it.id } } ?: -1
        // Only retain older pages when the server snapshot and our window overlap.
        if (!page.oldest && overlap >= 0) return copy(messages = messages.take(overlap) + page.messages)
        return copy(messages = page.messages, more = before, newer = after, historyLimited = limited)
    }

    // A subscription request can race a new message. Keep the activity for this queue
    // separate from membership, including after the message is read or sent by us.
    private fun noteChannelActivity(chat: Conversation) {
        val id = (chat as? Conversation.Thread)?.channel?.id ?: return
        if (current.subscriptions[id]?.recentlyActive == false && id !in current.reactivatedChannels)
            current = current.copy(reactivatedChannels = current.reactivatedChannels + id)
    }

    private fun reflectSend(key: String, sent: Long?) {
        if ((current.screen as? Screen.Thread)?.chat?.key != key) return publish()
        val draft = drafts[key]?.takeUnless { it.sending }
        current = current.copy(sending = drafts.sending(key), draft = draft?.text.orEmpty(),
            sendProblem = draft?.problem, sentId = sent)
    }

    /** Capture on the UI dispatcher; a review can parse the snapshot on a worker. */
    fun localRenderer(destination: Conversation? = null): (String, Boolean) -> String {
        val subscribed = current.subscriptions.values
        val channelId = (destination as? Conversation.Thread)?.channel?.id
        val tag = channels.defaultCode(channelId?.let(current.subscriptions::get))
        val directory = groups.mentionGroups()
        val custom = emoji.catalog.value.names
        val emoticons = preferences.state.value.emoticons == true
        val shortcuts = LinkShortcuts(composer.linkifiers.value)
        val me = client.me
        return { text, images ->
            localMarkdown(text, groups = directory, defaultCode = tag, imagePreviews = images,
                custom = custom, emoticons = emoticons, shortcuts = shortcuts) { name, topic ->
                val channel = subscribed.singleOrNull { it.channel.name.equals(name, ignoreCase = true) }?.channel
                if (topic == null) channel?.fragment() else channel?.let { Conversation.Thread(it, topic).fragment(me) }
            }
        }
    }

    private fun localHtml(text: String, destination: Conversation) = localRenderer(destination)(text, current.previews.images)

    private fun send(reviewed: Boolean = false) {
        val chat = (current.screen as? Screen.Thread)?.chat ?: return
        val text = current.draft
        if (text.messageLength() !in 1..savedFeatures().messageLimit || !canReply(chat)) return
        typing.stop()
        val draft = drafts[chat.key]
        if (!reviewed && broadcasts.review(chat, text, BroadcastAction.Send, current = {
                drafts[chat.key] === draft && current.draft == text && current.inspection == null && canReply(chat)
            }) { send(reviewed = true) }) return
        val version = current.permissionVersion
        val echo = client as? EchoClient
        val attempt = drafts.begin(chat, echo?.echoQueue)
        val lookupSession = lookup.session
        val widget = widgetCommand(text)
        val preview = Message(0, client.me, chat, current.messageRules.now(), if (widget == null) localHtml(text, chat) else "",
            unread = false, widget = widget, action = text.isActionMessage())
        val previous = outbox.add(attempt, preview) {
            if (lookup.session == lookupSession && preferences.state.value.goToSent != false) lookup.close()
        }
        val grants = postingCheck
        current = current.copy(sending = true, draft = "", sentId = null, sendProblem = null, problem = null)
        scope.launch {
            val sent = try {
                previous?.await()
                flushDrafts()
                if (!outbox.pending(attempt)) return@launch
                if (!canReply(chat) || reviewed && version != current.permissionVersion ||
                    grants !== postingCheck && postingIssue(chat) != null ||
                    text.messageLength() > savedFeatures().messageLimit)
                    throw ChatFailure(if (attempt.uncertain) Problem.Send else Problem.Rejected)
                echo?.send(chat, text, attempt) ?: client.send(chat, text, attempt.id)
            } catch (e: Exception) {
                ensureActive()
                if (outbox.finish(attempt, (e as? ChatFailure)?.problem ?: Problem.Send)) reflectSend(chat.key, null)
                return@launch
            }
            ensureActive()
            if (!outbox.finish(attempt, null, sent)) return@launch // already delivered on the queue
            noteChannelActivity(chat)
            reflectSend(chat.key, sent)
            if (attempt.queue != null && attempt.queue == echo?.echoQueue) delay(1000)
            if (!outbox.awaitingRow(attempt)) return@launch
            cache.invalidateConversation(chat)
            offlineHistory.apply(setOf(Change.NewMessage), current)
            val visible = (current.screen as? Screen.Thread)?.chat
            if (visible?.key == chat.key || visible == null && current.feed != null) {
                if (visible != null && current.newer) dispatch(Action.Latest) else load(silent = true)
            }
        }
    }

    private fun setVisibility(action: Action.SetVisibility) {
        val value = action.value
        val level = preferences.state.value.featureLevel
        val thread = action.target ?: ((current.screen as? Screen.Thread)?.chat as? Conversation.Thread ?: return)
        val before = current.topicSettings.entries[thread.key]
        if (current.changing != null || !value.supported(level) || value == (before?.visibility ?: TopicVisibility.Default)) return
        if (thread.topic.isEmpty() && level < 334 || thread.key in current.topicMoves) return
        if (action.target != null) {
            val screen = current.screen
            val listed = when {
                current.topicBrowser != null -> before?.name == thread.topic
                screen is Screen.Topics -> screen.channel == thread.channel && current.topics.any { it.name == thread.topic }
                !current.mutesLoaded -> false
                screen is Screen.Results && screen.inbox -> {
                    // Queue summaries identify channels by ID only. The subscription below verifies the current name and access.
                    val row = current.unreads?.byConversation?.get(thread.key) ?: current.inboxPage().find { it.chat.key == thread.key }
                    (row?.chat as? Conversation.Thread)?.topic == thread.topic
                }
                screen == Screen.Home(Tab.Recent) -> current.messages.lastOrNull { it.conversation.key == thread.key }?.conversation == thread
                screen is Screen.Timeline || screen is Screen.Results -> current.transcriptMessages().any {
                    it.conversation == thread && it.sender.id !in current.mutedUsers
                }
                else -> false
            }
            if (!listed) return
            if (action.before != before || current.subscriptions[thread.channel.id]?.channel != thread.channel) return
        }
        val next = thread.setting(value, System.currentTimeMillis() / 1000)
        pending.topic = next
        current = current.copy(changing = current.messages.lastOrNull()?.id ?: 0L, problem = null, topicFailure = null)
        scope.launch {
            try {
                client.visibility(thread, value)
                ensureActive()
                // A queue update or a fresh registration supersedes a delayed response.
                if (pending.topic != null) {
                    pending.topic = null
                    current = current.copy(topicSettings = current.topicSettings.apply(listOf(next)))
                    offlineHistory.apply(setOf(Change.Visibility(listOf(next))), current)
                }
            } catch (e: Exception) {
                ensureActive()
                if (pending.topic != null) {
                    val issue = (e as? ChatFailure)?.problem ?: Problem.Server
                    pending.topic = null
                    current = if (current.topicBrowser == null) current.copy(problem = issue) else current.copy(topicFailure = issue)
                }
            } finally {
                pending.topic = null
                current = current.copy(changing = null)
            }
        }
    }

    private fun forgetMove(key: String) {
        drafts.routes = current.topicMoves - key
        current = current.copy(topicMoves = drafts.routes, moveReview = null)
    }

    private fun applyMoves(moves: List<TopicMove>) {
        val here = (current.screen as? Screen.Thread)?.chat?.key
        val watched = buildSet {
            if (here != null) add(here)
            for (page in history) (page.screen as? Screen.Thread)?.let { add(it.chat.key) }
            for (draft in localDrafts.value) add(draft.chat.key)
        }
        val routes = current.topicMoves.redirects(moves, watched)
        val changed = routes[here] != current.topicMoves[here]
        if (changed) {
            moveCheck?.cancel()
            typing.stop()
        }
        drafts.routes = routes
        current = current.copy(topicMoves = routes, moveReview = current.moveReview.takeUnless { changed })
    }

    private fun reviewMove(move: TopicMove, expected: Conversation.Thread? = null, transfer: Boolean = false) {
        val key = (current.screen as? Screen.Thread)?.chat?.key ?: return
        if (current.topicMoves[key] != move || current.moveReview?.checking == true) return
        val draft = drafts[key]
        if (transfer && (draft?.movable != true || drafts.sending(key) || drafts.sending(move.to))) return
        current = current.copy(moveReview = MoveReview(move))
        moveCheck = scope.launch {
            try {
                val chat = client.movedTopic(move)
                ensureActive()
                if (current.topicMoves[key] != move) return@launch
                // A rename, access change or a new draft invalidates the previous review.
                if (chat != expected || transfer && (drafts[key] != draft || drafts.sending(key) || drafts.sending(move.to))) {
                    current = current.copy(moveReview = MoveReview(move, chat, checking = false))
                    return@launch
                }
                if (transfer) drafts.move(requireNotNull(draft), chat)
                if (localDrafts.value.none { it.chat.key == key }) forgetMove(key)
                push(Screen.Thread(chat, move.anchor))
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(moveReview = MoveReview(move, problem = (e as? ChatFailure)?.problem ?: Problem.Server, checking = false))
            }
        }
    }

    private fun startMove(id: Long, thread: Conversation.Thread, source: MessageMove? = null) {
        if (current.changing != null || current.markingRange || current.inspection != null || current.moving != null ||
            lookup.state.value != null || drafts.sending(thread.key)) return
        val range = if (source == null) MoveRange.EntireTopic else MoveRange.One
        inspection?.cancel()
        current = current.copy(moving = MoveEditor(Move(id, thread, thread, range), source = source), problem = null)
        inspection = scope.launch {
            try {
                val channels = (client.channels() + thread.channel).distinctBy { it.id }.sortedBy { it.name.lowercase() }
                ensureActive()
                current = current.copy(moving = current.moving?.copy(channels = channels))
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    suspend fun topicAccess(review: TopicDeletion): MoveAccess? {
        val check = MessageCheck(client, current.messageRules)
        val channel = check.channel(review.thread.channel.id)
        if (channel.channel.name != review.thread.channel.name) return null
        return check.access(channel).takeIf { current.topicDeletion() == review }
    }

    suspend fun moveOptions(move: Move): MoveOptions = moveOptions(move, confirming = false)

    private fun moveTimestamp(move: Move): Long? {
        if (current.moving?.source?.visible(current) == false) return null
        val loaded = current.messages.messageById(move.messageId)
        if (loaded != null) return loaded.timestamp.takeIf { loaded.conversation.key == move.from.key }
        // A server-proposed starting message can be outside the visible page.
        return current.moving?.takeIf { it.move.from == move.from }?.start?.takeIf { it.id == move.messageId }?.timestamp
    }

    private suspend fun moveOptions(move: Move, confirming: Boolean): MoveOptions {
        val anchor = moveTimestamp(move) ?: throw ChatFailure(Problem.Forbidden)
        if (move.from.key in current.topicMoves) throw ChatFailure(Problem.Forbidden)
        return client.moveOptions(move, current.messageRules, anchor, confirming)
    }

    private fun reviewRecentMove(editor: MoveEditor) {
        if (current.moving != editor || editor.finding || current.changing != null || editor.move.range != MoveRange.EntireTopic) return
        val move = editor.move.copy(to = current.destination(editor.move) ?: return)
        val version = current.permissionVersion
        val rules = current.messageRules
        inspection?.cancel()
        current = current.copy(moving = editor.copy(finding = true), problem = null)
        inspection = scope.launch {
            try {
                val choices = moveOptions(move)
                val issue = choices.issue(move, rules.now())
                if (issue != MoveIssue.Expired && (issue != null || editor.deadline?.first == null)) throw ChatFailure(Problem.Forbidden)
                val start = client.recentStart(move, editor.deadline, choices, rules)
                ensureActive()
                if (version != current.permissionVersion || move.from.key in current.topicMoves) throw ChatFailure(Problem.Forbidden)
                val next = if (start == null) editor.copy(deadline = MoveWindow(null)) else editor.copy(
                    move = editor.move.copy(messageId = start.id, range = MoveRange.FromHere), start = start, deadline = null)
                current = current.copy(moving = next)
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(moving = editor, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    suspend fun canDeleteTopic(review: TopicDeletion): Boolean =
        review == current.topicDeletion() && canDeleteChat(review.forVisit(current.visit))

    private fun availableForDeletion(review: ChatDeletion) = scope.isActive && !offline.value &&
        !current.markingRange && current.inspection == null && current.moving == null && !current.sending &&
        schedule.state.value?.busy != true && !drafts.sending(review.chat.key) && outbox.snapshot(Feed.Chat(review.chat)).isEmpty() &&
        review.visible(state.value, client.me, directs, preferences.state.value, folders.state.value)

    private suspend fun deletionAccess(review: ChatDeletion, valid: () -> Boolean): Boolean {
        val chat = review.chat
        if (client.currentRole() !in setOf(UserRole.Owner, UserRole.Administrator) || !valid()) return false
        if (chat is Conversation.Thread && (client.channelInfo(chat.channel.id).channel != chat.channel || !valid())) return false
        return client.messageConversation(review.anchor).key == chat.key && valid()
    }

    suspend fun canDeleteChat(review: ChatDeletion): Boolean {
        fun valid() = current.changing == null && availableForDeletion(review)
        return valid() && deletionAccess(review, ::valid)
    }

    private fun deleteChat(review: ChatDeletion) {
        if (current.changing != null || !availableForDeletion(review)) return
        val chat = review.chat
        val queue = cache.queue
        val actor = client.me.id
        typing.stop()
        current = current.copy(changing = review.anchor, deletingTopic = chat.key, problem = null)
        scope.launch {
            var submitted = false
            val removed = mutableSetOf<Long>()
            // The original visit authorizes the first write. Navigation and our own delete
            // events can then remove the reviewed row while the frozen list is in progress.
            fun valid() = isActive && cache.queue === queue && client.me.id == actor && !offline.value &&
                current.permissionVersion == review.version && current.deletingTopic == chat.key &&
                if (submitted) chat is Conversation.Direct && current.mutesLoaded && chat.people.none { it.id in current.mutedUsers }
                else current.visit == review.visit && availableForDeletion(review)
            try {
                if (!valid()) return@launch
                when (chat) {
                    is Conversation.Thread -> {
                        if (!deletionAccess(review, ::valid)) throw ChatFailure(Problem.Forbidden)
                        submitted = true
                        client.deleteTopic(chat)
                    }
                    is Conversation.Direct -> client.clearDirect(chat, review.anchor, current.messageRules, ::valid,
                        removing = { submitted = true }, removed = { removed.add(it) })
                }
                ensureActive()
                if (chat is Conversation.Thread) {
                    clearAlerts(AlertRemoval(topic = AlertTarget.topic(chat.channel.id, chat.topic)))
                    links.topics.delete(chat)
                    removed.add(review.anchor)
                    forgetTopic(chat, removed)
                }
                reconcileDeletion(chat, removed, complete = true)
                if (current.visit == review.visit && current.screen is Screen.Thread) {
                    if (history.isEmpty()) dispatch(Action.Select(if (chat is Conversation.Direct) Tab.Direct else Tab.Recent))
                    else dispatch(Action.Back)
                } else refreshAfterDeletion(chat)
            } catch (e: Exception) {
                ensureActive()
                if (current.problem == null) {
                    val problem = when {
                        submitted && chat is Conversation.Direct -> Problem.ChatDeletion
                        current.visit != review.visit -> null
                        submitted -> Problem.TopicDeletion
                        else -> (e as? ChatFailure)?.problem ?: Problem.Server
                    }
                    if (problem != null) current = current.copy(problem = problem)
                }
                // Earlier batches may have committed even if the last response was lost.
                if (submitted) {
                    reconcileDeletion(chat, removed, complete = false)
                    refreshAfterDeletion(chat)
                }
            } finally {
                // Consume even an uncertain review whose anchor still appears in the refreshed page.
                val consume = submitted && current.visit == review.visit && current.permissionVersion == review.version
                current = current.copy(changing = null, deletingTopic = null,
                    permissionVersion = if (consume) current.permissionVersion + 1 else current.permissionVersion)
            }
        }
    }

    private fun refreshAfterDeletion(chat: Conversation) {
        // A silent reload would dismiss an unrelated error on the new screen.
        if (current.problem != null && current.problem != Problem.ChatDeletion && current.problem != Problem.TopicDeletion) return
        val affected = when (val feed = current.feed) {
            is Feed.Chat -> feed.conversation.key == chat.key
            is Feed.ChannelHistory -> chat is Conversation.Thread && feed.channel.id == chat.channel.id
            Feed.Directs -> chat is Conversation.Direct
            Feed.Recent, is Feed.Results -> true
            null -> chat is Conversation.Thread && (current.screen as? Screen.Topics)?.channel?.id == chat.channel.id
        }
        if (affected) load(silent = true, reconcile = true)
    }

    /** The topic endpoint returns no IDs. Evict known rows immediately, then reload exact windows. */
    private fun forgetTopic(chat: Conversation.Thread, removed: MutableSet<Long>) {
        fun Workspace.withoutTopic(): Workspace {
            for (row in messages) if (row.conversation.key == chat.key) removed.add(row.id)
            if ((screen as? Screen.Topics)?.channel?.id != chat.channel.id) return this
            return copy(topics = topics.filterNot { topicKey(chat.channel.id, it.name) == chat.key })
        }
        for (index in history.indices) history[index] = history[index].withoutTopic()
        current = current.withoutTopic()
        current.unreads?.byConversation?.get(chat.key)?.let { row ->
            row.revision?.collectInto(removed)
            removed.add(row.first)
            removed.add(row.last)
        }
    }

    private fun reconcileDeletion(chat: Conversation, ids: Set<Long>, complete: Boolean) {
        val refresh = !complete || chat is Conversation.Thread
        if (refresh) {
            cache.invalidateConversation(chat)
            offlineHistory.apply(setOf(Change.History), current)
        }
        if (ids.isEmpty()) return
        if (chat is Conversation.Direct) {
            clearAlerts(AlertRemoval(ids))
            // The index knows only the latest ID. A partial write can leave older history.
            if (complete) directs.deleted(ids)
        }
        val linksRemoved = listOf(LinkUpdate(ids.toList(), deleted = true))
        outbox.changed(linksRemoved)
        pending.relocated(linksRemoved)
        links.topics.apply(linksRemoved)
        val update = MessageUpdate.Delete(ids)
        val updates = listOf(update)
        pending.receive(updates)
        pageChanges?.receive(updates)
        updateCache(updates)
        lookup.confirm(update)
        if (!refresh) offlineHistory.apply(setOf(Change.MessageUpdates(updates)), current)
        val counts = current.unreads?.let { index ->
            val row = index.byConversation[chat.key] ?: return@let index
            if (complete && row.revision == null && row.first in ids && row.last in ids) index.copy(rows = index.rows - row)
            else pending.confirmedReads.confirm(index, ids, null)
        }
        current = current.withRevisions(current.messages.withMetadata(update)).copy(unreads = counts)
    }

    suspend fun participants(chat: Conversation, previous: Participants? = null): Participants {
        val visit = current.visit
        fun valid() = current.visit == visit && current.mutesLoaded && (current.screen as? Screen.Thread)?.chat == chat &&
            chat.key !in current.topicMoves && !chat.mutedDirect(current.mutedUsers)
        if (!valid()) throw ChatFailure(Problem.Forbidden)
        val rows = client.participants(chat, previous)
        if (!valid()) throw ChatFailure(Problem.Forbidden)
        return rows
    }

    private fun changeTopic(requested: Move, accepted: MoveImpact? = null) {
        val move = requested.copy(to = current.destination(requested) ?: return)
        val screen = current.screen
        val visit = current.visit
        val thread = move.from
        if (screen is Screen.Thread) {
            if (screen.chat.key != thread.key) return
        } else if (current.moving?.source?.thread != thread) return
        val id = move.messageId
        val draft = drafts[thread.key]
        val version = current.permissionVersion
        if (current.changing != null || drafts.sending(thread.key) || drafts.sending(move.to.key)) return
        inspection?.cancel()
        current = current.copy(changing = id, problem = null)
        scope.launch {
            try {
                val options = moveOptions(move, confirming = true)
                if (options.issue(move, current.messageRules.now()) != null) throw ChatFailure(Problem.Forbidden)
                val impact = client.moveImpact(move, options, current.messages.messageById(id))
                val source = client.messageConversation(id) as? Conversation.Thread
                ensureActive()
                if (current.visit != visit) return@launch
                if (version != current.permissionVersion || source?.key != thread.key || move.resolution && source.topic != thread.topic ||
                    moveTimestamp(move) == null || thread.key in current.topicMoves ||
                    current.destination(move) != move.to || current.topicRules.issue(move.to.topic, options.policy) != null ||
                    drafts.sending(thread.key) || drafts.sending(move.to.key) || options.issue(move, current.messageRules.now()) != null)
                    throw ChatFailure(Problem.Forbidden)
                if (impact != null && impact != accepted) {
                    val editor = current.moving ?: MoveEditor(move)
                    current = current.copy(moving = editor.copy(impact = impact))
                    return@launch
                }
                val queue = liveQueue
                client.move(move)
                ensureActive()
                // PATCH returns a count, not the IDs. The live queue supplies the
                // exact selection, including moves that race with other writers.
                val live = queue != null && queue === liveQueue
                if (!live) {
                    cache.invalidateMessages()
                    offlineHistory.apply(setOf(Change.History), current)
                }
                links.topics.move(move)
                if (move.range != MoveRange.One && thread.key != move.to.key && current.topicMoves[thread.key] == null)
                    applyMoves(listOf(TopicMove(thread.key, move.to.channel.id, move.to.topic, id, move.range)))
                if (current.visit == visit) {
                    when {
                        screen is Screen.Thread && move.range == MoveRange.EntireTopic &&
                            (current.topicMoves[thread.key]?.to ?: thread.key) == move.to.key -> {
                            if (draft != null) drafts.move(draft, move.to)
                            if (localDrafts.value.none { it.chat.key == thread.key }) forgetMove(thread.key)
                            show(Workspace(screen = Screen.Thread(move.to, screen.target)))
                        }
                        else -> {
                            current = current.copy(moving = null)
                            if (!live) load(silent = true, reconcile = true)
                        }
                    }
                }
            } catch (e: Exception) {
                ensureActive()
                if (current.visit == visit) {
                    val editor = current.moving
                    current = if (e is MoveDeadline && editor != null && editor.move == requested)
                        current.copy(moving = editor.copy(deadline = e.window, impact = null))
                    else current.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
                }
            } finally {
                current = current.copy(changing = null)
            }
        }
    }

    private fun stopInvalidEdit() {
        if (current.inspection?.detail == Detail.Edit && current.editTarget(client.me.id) == null) {
            uploads.close()
            editTools.close()
            typing.stop()
            calls.close()
            gifs.close()
        }
    }

    private suspend fun checkedSource(message: Message): MessageInfo.Source {
        (message.conversation as? Conversation.Thread)?.let { client.channelInfo(it.channel.id) }
        val source = client.editSource(message.id)
        currentCoroutineContext().ensureActive()
        if (source.destination != message.conversation.key) throw ChatFailure(Problem.EditChanged)
        return source
    }

    // Keep failed edits separate from sendable drafts. Recover only after checking the
    // user still has edit access to the same message in the same conversation.
    private val interruptedEdits = mutableMapOf<Long, Inspection>()

    private fun inspect(id: Long, detail: Detail, item: String?, selection: MessageInfo.Source? = null) {
        val message = current.messages.messageById(id) ?: return
        if (!current.messageRules.canInspect(message, client.me.id, detail)) return
        if (detail == Detail.Edit) {
            if (current.changing != null || id in pending || message.conversation.mutedDirect(current.mutedUsers) || current.transcriptMessage(id) == null) return
            typing.stop()
        }
        if (detail == Detail.RenameWidget && message.sender.id != client.me.id) return
        if (detail in listOf(Detail.AddItem, Detail.RenameWidget, Detail.Voters) && (message.widget == null || message.collapsed)) return
        inspection?.cancel()
        editTools.close()
        current = current.copy(inspection = Inspection(id, detail, item = item), problem = null)
        if (detail == Detail.Reactions || detail == Detail.Voters) return // Follow live updates in the transcript.
        inspection = scope.launch {
            try {
                val info = when (detail) {
                    Detail.Edit -> checkedSource(message)
                    Detail.RenameWidget, Detail.AddItem -> MessageInfo.Widget(requireNotNull(message.widget))
                    Detail.Readers -> try {
                        MessageInfo.Readers(client.readers(id))
                    } catch (e: ChatFailure) {
                        MessageInfo.Readers(problem = e.problem)
                    }
                    Detail.History -> {
                        val revisions = client.revisions(id)
                        MessageInfo.History(revisions.visibleHistory(current.messageRules.history))
                    }
                    else -> selection ?: MessageInfo.Source(client.source(id), message.conversation.key)
                }
                ensureActive()
                if (detail == Detail.Quote && info is MessageInfo.Source) {
                    quote(message, info)
                } else {
                    val next = current.copy(inspection = Inspection(id, detail, info, item))
                    if (detail == Detail.Edit && next.editTarget(client.me.id) == null) throw ChatFailure(Problem.Forbidden)
                    val interrupted = if (detail == Detail.Edit) interruptedEdits.remove(id) else null
                    val source = interrupted?.info as? MessageInfo.Source
                    current = if (source != null && source.destination == (info as? MessageInfo.Source)?.destination &&
                        interrupted.edit?.text != info.text) {
                        next.copy(inspection = interrupted, problem = if (source == info) Problem.EditInterrupted else Problem.EditChanged)
                    } else next
                }
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(inspection = null, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    private suspend fun quote(message: Message, source: MessageInfo.Source) {
        val chat = client.messageConversation(message.id)
        currentCoroutineContext().ensureActive()
        if (chat is Conversation.Direct && postingIssue(chat) != null) throw ChatFailure(Problem.QuoteUnavailable)
        val thread = current.screen as? Screen.Thread
        val live = current.transcriptMessage(message.id)
        if (chat.key != source.destination || live?.conversation?.key != chat.key || live.sender.id != message.sender.id ||
            live.html != message.html || live.collapsed || live.sender.id in current.mutedUsers ||
            thread != null && thread.chat.key != chat.key) throw ChatFailure(Problem.QuoteUnavailable)
        appendQuote(chat, message.id, message.id, live.copy(conversation = chat).quoted(source.text, client.me))
    }

    private fun canAppendQuote(chat: Conversation) = !chat.mutedDirect(current.mutedUsers) && canReply(chat) &&
        !drafts.sending(chat.key) && drafts[chat.key]?.movable != false

    private fun appendQuote(chat: Conversation, from: Long?, target: Long?, text: String) {
        if (!canAppendQuote(chat)) throw ChatFailure(Problem.QuoteUnavailable)
        current = current.copy(inspection = null)
        if ((current.screen as? Screen.Thread)?.chat?.key != chat.key) {
            if (from != null && (current.screen is Screen.Timeline || current.screen is Screen.Results)) current = current.copy(feedAnchor = from)
            push(Screen.Thread(chat, target))
        } else if (from == null) {
            // Return to the composer even when sharing into a conversation that's already open.
            show(Workspace(screen = Screen.Thread(chat)))
        }
        val prefix = current.draft.let { if (it.isEmpty()) "" else "$it\n\n" }
        dispatch(Action.Edit(prefix + text))
    }

    suspend fun messageAccess(message: Message): MessageAccess {
        val rules = current.messageRules
        val version = current.permissionVersion
        val visit = current.visit
        val check = MessageCheck(client, rules)
        val delete = client.deleteAccess(message, rules, check)
        val thread = message.conversation as? Conversation.Thread
        val move = if (thread != null && rules.level >= 0 && delete != DeleteAccess.Unavailable && thread.key !in current.topicMoves) {
            val channel = check.channel(thread.channel.id)
            if (channel.channel.name == thread.channel.name) MessageMove(message.id, thread, message.sender.id, message.timestamp,
                visit, version, check.access(channel)).takeIf { it.visible(current) } else null
        } else null
        currentCoroutineContext().ensureActive()
        return if (visit == current.visit && version == current.permissionVersion) MessageAccess(delete, move) else MessageAccess(DeleteAccess.None)
    }

    private suspend fun deleteAccess(message: Message): DeleteAccess {
        val version = current.permissionVersion
        val access = client.deleteAccess(message, current.messageRules)
        return if (current.permissionVersion == version) access else DeleteAccess.None
    }

    private fun changeMessage(id: Long, change: MessageChange, reviewed: Boolean = false, clearing: Boolean = false) {
        if ((change is MessageChange.Star || change == MessageChange.Unread) && current.markingRange) return
        if (change is MessageChange.HidePreviews && !current.canHideLinkPreviews) return
        if (current.changing != null || pending.blocks(id, change)) return
        val message = current.messages.messageById(id) ?: return
        val picker = current.reactionPicker?.takeIf { change is MessageChange.React && it.target.id == id }
        val view = current.inspection
        if (change is MessageChange.Edit) {
            if (current.editTarget(client.me.id)?.id != id || (view?.info as? MessageInfo.Source)?.text != change.original ||
                !clearing && (view.edit?.text != change.replacement || change.replacement.messageLength() !in 1..savedFeatures().messageLimit) ||
                change.original == change.replacement ||
                editTools.panel.value != null || uploads.state.value != null || library.state.value?.target?.editing != null) return
            typing.stop()
            if (!clearing && !reviewed && broadcasts.review(message.conversation, change.replacement, BroadcastAction.Edit, current = {
                    current.inspection === view && current.editTarget(client.me.id)?.id == id
                }) { changeMessage(id, change, reviewed = true) }) return
        }
        val updated = if (change is MessageChange.Interact) {
            val widget = message.widget ?: return
            if (message.collapsed) return
            val result = widget.apply(change.action, client.me.id, message.sender.id)
            if (result == widget) return
            result
        } else null
        val screen = current.screen
        val version = current.permissionVersion
        val content = when (change) {
            is MessageChange.Edit -> {
                val text = change.replacement.ifEmpty { "(deleted)" }
                ContentChange(message, localHtml(text, message.conversation), text.isActionMessage())
            }
            MessageChange.Delete -> ContentChange(message, null)
            else -> null
        }
        val exclusive = content != null || change == MessageChange.Unread
        val visit = current.visit
        pending.start(message, change, client.me.id, updated, content)
        current = current.copy(changing = id.takeIf { exclusive }, problem = null,
            reactionPicker = picker?.copy(failed = null) ?: current.reactionPicker,
            inspection = view.takeUnless { change is MessageChange.Edit })
        scope.launch {
            try {
                if (change is MessageChange.Edit) {
                    val fresh = checkedSource(message)
                    if (current.visit != visit) {
                        interruptedEdits[id] = requireNotNull(view)
                        return@launch
                    }
                    if (change.replacement.messageLength() > savedFeatures().messageLimit) throw ChatFailure(Problem.EditInterrupted)
                    if (fresh != view?.info) throw ChatFailure(Problem.EditChanged)
                    if (current.permissionVersion != version || current.copy(inspection = view).editTarget(client.me.id)?.id != id)
                        throw ChatFailure(Problem.Forbidden)
                }
                if (change == MessageChange.Delete) {
                    val access = deleteAccess(message)
                    if (!current.messageRules.deletable(message, access) || client.messageConversation(id).key != message.conversation.key ||
                        current.permissionVersion != version || current.visit != visit ||
                        current.messages.messageById(id)?.let { it.html == message.html && it.conversation.key == message.conversation.key } != true ||
                        !current.messageRules.deletable(message, access)) throw ChatFailure(Problem.Forbidden)
                }
                // A mark-as-read already in flight must not undo the user's explicit unread action.
                if (change == MessageChange.Unread) reads[id]?.join()
                if (change is MessageChange.React && !pending.awaiting(id, change)) return@launch
                val queue = liveQueue
                client.change(id, change)
                ensureActive()
                if (change == MessageChange.Delete) {
                    emojiFrequency.forget(id)
                    clearAlerts(AlertRemoval(setOf(id)))
                }
                val stars = pending.confirmedStars(id, current.starCount)
                val live = content != null && queue != null && queue === liveQueue
                val preview = content != null && pending.awaiting(content)
                val confirmed = pending.finish(id, change)
                if (change is MessageChange.React && confirmed == null) return@launch
                val drained = change == MessageChange.Delete && (current.more || current.newer) && current.messages.singleOrNull()?.id == id
                val reload = content != null && !live || updated != null || drained
                if (reload) cache.invalidateMessages()
                if (confirmed != null) confirm(confirmed, stars, if (change == MessageChange.Unread) UnreadMark(message) else null)
                if (content != null && preview) {
                    // Keep the accepted preview until the queue supplies the final HTML.
                    pageChanges?.content?.add(content)
                    previewRequest?.changes?.content?.add(content)
                    if (live) cache.accept(content)
                    for (index in history.indices) history[index] = content.apply(history[index])
                    val rows = content.apply(current).messages
                    if (rows !== current.messages) current = current.withRevisions(rows)
                }
                if (reload || change is MessageChange.Collapse)
                    offlineHistory.apply(setOf(Change.History), current)
                if (preview || change is MessageChange.Collapse)
                    links.topics.apply(listOf(LinkUpdate(listOf(id), edited = id, deleted = change == MessageChange.Delete)))
                // A strike toggles, so never reapply it to a newer snapshot from the event queue.
                if (updated != null) current = current.copy(messages = current.messages.map {
                    if (it.id == id && it.widget == message.widget) it.copy(widget = updated) else it
                })
                if (current.screen == screen) {
                    if (change is MessageChange.Edit && current.inspection == null) editTools.close()
                    if (view?.id == id && current.inspection === view) current = current.copy(inspection = null)
                    if (change == MessageChange.Unread && (screen is Screen.Thread || screen is Screen.Timeline)) leaveUnread()
                    else if (reload || current.feed is Feed.Results && !live) load(silent = true, reconcile = true,
                        searchChanges = confirmed?.let { listOf(it) })
                }
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Server
                if (change is MessageChange.React) {
                    // A matching queue event or deletion already settled this write.
                    if (pending.finish(id, change) == null) return@launch
                    val active = current.reactionPicker
                    if (active != null && active.target === picker?.target && problem != Problem.Forbidden &&
                        problem != Problem.Credentials && problem != Problem.MissingChannel)
                        current = current.copy(reactionPicker = active.copy(failed = change.emoji))
                    else current = current.copy(problem = problem)
                } else if (change !is MessageChange.Edit) current = current.copy(problem = problem)
                else if (current.visit == visit && current.inspection == null && !message.conversation.mutedDirect(current.mutedUsers) &&
                    current.transcriptMessage(id)?.conversation?.key == message.conversation.key) {
                    pending.finish(id)
                    current = current.copy(inspection = view, problem = problem)
                } else interruptedEdits[id] = requireNotNull(view)
            } finally {
                pending.finish(id, change)
                if (exclusive) current = current.copy(changing = null) else publish()
            }
        }
    }

    private fun unstar(review: StarReview) {
        if (current.markingRange || current.changing != null || pending.starring || current.starReview(preferences.state.value.featureLevel) != review) return
        current = current.copy(markingRange = true, problem = null)
        scope.launch {
            var failure: Problem? = null
            try {
                client.unstar(review.scope)
                cache.invalidateMessages()
            } catch (e: ChatFailure) {
                failure = Problem.Unstar
            } finally {
                current = current.copy(markingRange = false)
            }
            ensureActive()
            load(silent = true, reconcile = true)
            if (failure != null) current = current.copy(problem = failure)
        }
    }

    private fun markRange(action: Action.MarkRange) {
        val screen = current.screen
        if (preferences.state.value.featureLevel < 155) return
        // A position-only search can have an empty narrow, covering the whole organization.
        if (screen is Screen.Results && (!screen.query.canMarkRange || screen.inbox && !current.inboxFilter.canMarkAll)) return
        val feed = if (screen is Screen.Topics) Feed.ChannelHistory(screen.channel) else current.feed ?: return
        updateReadRange(feed, action.read, null)
    }

    private fun updateReadRange(feed: Feed, read: Boolean, start: Long?, valid: () -> Boolean = { true }) {
        val screen = current.screen
        val visit = current.visit
        if (current.markingRange || current.changing != null || !read && feed == Feed.Recent) return
        current = current.copy(markingRange = true, problem = null)
        scope.launch(start = if (read) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
            try {
                ensureActive()
                if (!read) reads.values.toSet().joinAll()
                if (current.visit != visit || !valid()) return@launch
                val queue = cache.queue
                val selection = if (read) current.rangeReads(feed) else null
                if (selection != null) {
                    pending.readRange(selection)
                    publish()
                }
                client.markRange(feed, read, start)
                ensureActive()
                val confirmed = pending.finishRange()
                if (confirmed.isNotEmpty()) confirm(MessageUpdate.Flags(confirmed, MessageUpdate.Flag.Read, true))
                // confirm() already patched every cached window and any in-flight page.
                // Search membership still needs a fresh result from Zulip.
                if (selection?.complete == true && queue != null && cache.queue === queue) {
                    if (current.feed is Feed.Results) load(silent = true, reconcile = true)
                    return@launch
                }
                cache.invalidateMessages()
                if (current.visit == visit && !read && (screen is Screen.Thread || screen is Screen.Timeline)) leaveUnread()
                else load(silent = true, reconcile = true)
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Server
                // Earlier batches may have succeeded even when the last response was lost.
                cache.invalidateMessages()
                load(silent = true, reconcile = true)
                current = current.copy(problem = problem)
            } finally {
                pending.finishRange()
                current = current.copy(markingRange = false)
            }
        }
    }

    private fun leaveUnread() {
        // Returning to another transcript could immediately mark the same messages read.
        while (history.lastOrNull()?.screen.let { it is Screen.Timeline || it is Screen.Thread }) history.removeLast()
        dispatch(Action.Back)
    }

    private fun markRead(visible: List<Long>, manual: Boolean = false) {
        val screen = current.screen
        val search = screen is Screen.Results && !screen.inbox
        if (current.markingRange || screen !is Screen.Thread && screen !is Screen.Timeline && !(manual && search)) return
        val ids = current.visibleReads(visible, reads.keys)
        if (ids.isEmpty()) return
        pending.read(ids)
        publish()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                client.markRead(ids)
                val confirmed = pending.finishRead(ids)
                if (confirmed.isNotEmpty()) confirm(MessageUpdate.Flags(confirmed, MessageUpdate.Flag.Read, true))
                if (screen is Screen.Results && current.screen == screen && screen.query.terms.any { it.operator == "is" && it.operand == "unread" })
                    load(silent = true, reconcile = true, searchChanges = listOf(MessageUpdate.Flags(ids.toSet(), MessageUpdate.Flag.Read, true)))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                // Automatic reads retry on a subsequent visible snapshot.
                if (manual && ids.any { current.messages.messageById(it) != null }) {
                    current = current.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
                }
            } finally {
                ids.forEach { reads.remove(it) }
                pending.finishRead(ids)
                publish()
            }
        }
        ids.forEach { reads[it] = job }
        job.start()
    }
}
