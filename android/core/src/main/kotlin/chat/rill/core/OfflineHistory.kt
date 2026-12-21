package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Local text only. No HTML, download URLs or live actions. */
data class OfflineRow(val id: Long, val key: String, val title: String, val sender: String,
                      val timestamp: Long, val text: String, val unread: Boolean)

enum class OfflineSize(val limit: Int) { Small(75), Medium(250), Large(500) }

data class OfflineCopy(val savedAt: Long, val rows: List<OfflineRow>,
                       val destinations: Map<String, Conversation> = emptyMap()) {
    fun available(now: Long) = now >= savedAt && now - savedAt < lifetime

    companion object {
        const val lifetime = 86_400L
        internal fun capture(messages: List<Message>, muted: Set<Long>, emptyTopic: String?, now: Long,
                             subscriptions: Map<Long, Subscription>, policies: Map<String, TopicVisibility>,
                             size: OfflineSize = OfflineSize.Small): OfflineCopy {
            var remaining = 128 * 1024
            val destinations = mutableMapOf<String, Conversation>()
            val rows = buildList {
                for (message in messages.takeLast(size.limit).asReversed()) {
                    val chat = message.conversation
                    if (message.collapsed || message.sender.id in muted) continue
                    if (chat is Conversation.Direct && chat.people.any { it.id in muted }) continue
                    if (chat is Conversation.Thread && (chat.channel.id !in subscriptions ||
                            chat.visibility(policies, subscriptions) == TopicVisibility.Muted)) continue
                    val title = when (chat) {
                        is Conversation.Thread -> "#${chat.channel.name} › ${chat.topic.ifEmpty { emptyTopic ?: "(no topic)" }}"
                        is Conversation.Direct -> chat.title
                    }
                    val text = message.widget?.let { message.preview } ?: message.body.blocks.visibleText()
                    if (text.isBlank()) continue
                    val metadata = if (chat.key in destinations) 0 else when (chat) {
                        is Conversation.Thread -> chat.channel.name.length + chat.topic.length
                        is Conversation.Direct -> chat.people.sumOf { it.name.length }
                    }
                    val cost = text.length + title.length + chat.key.length + message.sender.name.length + metadata
                    if (cost > remaining) break
                    remaining -= cost
                    destinations.putIfAbsent(chat.key, chat)
                    add(OfflineRow(message.id, chat.key, title, message.sender.name, message.timestamp, text, message.unread))
                }
            }
            return OfflineCopy(now, rows.reversed(), destinations)
        }
    }
}

private fun List<Block>.visibleText(): String = joinToString("\n") { block ->
    when (block) {
        is Block.Paragraph -> block.spans.joinToString("") { it.text }
        is Block.Item -> block.marker + " " + block.body.visibleText()
        is Block.Quote -> block.body.visibleText().prependIndent("> ")
        is Block.Code -> block.text.removeSuffix("\n")
        is Block.Spoiler -> block.header.ifBlank { "…" }
        is Block.Table -> block.rows.joinToString("\n") { row -> row.joinToString(" | ") { cell -> cell.spans.joinToString("") { it.text } } }
        Block.Rule -> "———"
        is Block.ImagePreview, is Block.LinkPreview -> ""
    }
}.trimEnd('\n')

/** A null size disables storage. A size without a copy keeps the choice across invalidations. */
class OfflineStorage(val size: OfflineSize?, val save: suspend (size: OfflineSize?, copy: OfflineCopy?) -> Unit)
data class OfflineState(val size: OfflineSize?, val copy: OfflineCopy? = null, val busy: Boolean = false, val problem: Problem? = null) {
    val enabled get() = size != null
}

/** Only a fresh Recent response can supply rows. Live read flags can update existing
 * rows but must never extend their lifetime or resurrect inaccessible messages. */
class OfflineHistory internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val storage: OfflineStorage?, private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {
    private val mutable = MutableStateFlow(OfflineState(storage?.size))
    val state = mutable.asStateFlow()
    private val writes = Mutex()
    private var request: Job? = null
    private var recent: CompletableDeferred<Page>? = null
    private var muted: Set<Long>? = null
    private var subscriptions: Map<Long, Subscription>? = null
    private var policies = emptyMap<String, TopicVisibility>()
    private var emptyLabel: String? = null
    private var connected = false

    // Capture this receiver before starting a foreground request. An event that
    // invalidates its result will also replace the receiver.
    internal fun receiver(): ((Page) -> Unit)? = recent?.let { pending -> { page -> pending.complete(page) } }

    internal fun disconnect(denied: Boolean = false) {
        connected = false
        muted = null
        if (denied) mutable.value.size?.let { replace(it, fetch = false) }
    }

    internal fun apply(changes: Set<Change>, workspace: Workspace) {
        if (Change.Disconnected in changes) {
            disconnect(Change.AccessDenied in changes)
            return
        }
        if (Change.Registered in changes) {
            connected = true
            muted = null
        }
        if (Change.Registered in changes || Change.Channels in changes) subscriptions = null
        if (changes.any { it is Change.Subscriptions }) subscriptions = workspace.subscriptions
        if (connected && changes.any { it is Change.MutedUsers }) muted = workspace.mutedUsers
        policies = workspace.policies
        emptyLabel = workspace.topicRules.emptyLabel
        val size = mutable.value.size ?: return
        val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items
        val flags = updates?.filterIsInstance<MessageUpdate.Flags>()
        val contentChanged = Change.History in changes && (flags == null || flags.any { it.flag == MessageUpdate.Flag.Collapsed })
        if (contentChanged || changes.any { it == Change.Registered || it == Change.Channels || it == Change.AccountChanged ||
                it == Change.People || it == Change.Groups || it is Change.Retention || it is Change.MutedUsers || it is Change.TopicMoves ||
                it is Change.Subscriptions || it is Change.Visibility }) {
            replace(size, fetch = true)
            return
        }
        val reads = flags.orEmpty().filter { it.flag == MessageUpdate.Flag.Read }
        if (Change.NewMessage in changes) replace(size, fetch = true, invalidate = false)
        else if (reads.isNotEmpty()) updateReads(reads)
    }

    internal fun confirmed(update: MessageUpdate.Flags) {
        if (update.flag == MessageUpdate.Flag.Read && connected && mutable.value.copy != null && recent == null)
            updateReads(listOf(update))
    }

    private fun updateReads(reads: List<MessageUpdate.Flags>) {
        val state = mutable.value
        val size = state.size ?: return
        val copy = state.copy
        // A pending Recent request may predate this batch. Replace its receiver so a
        // late response cannot overwrite newer flags, including for rows not yet saved.
        if (!connected || recent != null || state.problem != null || copy == null || !copy.available(now())) {
            replace(size, fetch = true, invalidate = false)
            return
        }
        val rows = copy.rows.map { row ->
            val flag = reads.lastOrNull { it.all || row.id in it.ids } ?: return@map row
            val unread = !flag.enabled
            if (row.unread == unread) row else row.copy(unread = unread)
        }
        if (rows == copy.rows) return
        val updated = copy.copy(rows = rows)
        // Publish before writing so the next batch includes every preceding change.
        request?.cancel()
        mutable.value = OfflineState(size, updated, busy = true)
        request = scope.launch {
            try {
                writes.withLock { storage?.save?.invoke(size, updated) }
                ensureActive()
                mutable.value = OfflineState(size, updated)
            } catch (_: Exception) {
                ensureActive()
                mutable.value = OfflineState(size, updated, problem = Problem.Storage)
            }
        }
    }

    internal fun mutesChanged(ids: Set<Long>) {
        if (muted == ids) return
        if (muted != null) muted = ids
        mutable.value.size?.let { replace(it, fetch = connected) }
    }

    fun enable(size: OfflineSize = mutable.value.size ?: OfflineSize.Small) =
        replace(size, fetch = true, invalidate = size != mutable.value.size)
    fun remove() = replace(null, fetch = false)

    private fun replace(size: OfflineSize?, fetch: Boolean, invalidate: Boolean = true) {
        request?.cancel()
        val previous = mutable.value
        val pending = CompletableDeferred<Page>()
        recent = pending.takeIf { fetch }
        mutable.value = OfflineState(size, previous.copy.takeUnless { invalidate }, busy = true)
        request = scope.launch {
            try {
                if (invalidate || previous.copy == null) writes.withLock { storage?.save?.invoke(size, null) }
                ensureActive()
                if (!fetch || size == null) {
                    mutable.value = OfflineState(size)
                    return@launch
                }
                val hidden = muted ?: throw ChatFailure(Problem.Network)
                if (!connected) throw ChatFailure(Problem.Network)
                val recentPage = withTimeoutOrNull(750) { pending.await() }
                if (!connected) throw ChatFailure(Problem.Network)
                val joined = subscriptions ?: client.subscriptions().associateBy { it.channel.id }
                ensureActive()
                subscriptions = joined
                // A normal foreground refresh only asks for 75 rows. It can satisfy a
                // larger copy only if it reaches the start of accessible history.
                val page = recentPage?.takeIf { it.oldest || it.messages.size >= size.limit }
                    ?: client.messages(Feed.Recent, Position.Latest, size.limit)
                ensureActive()
                if (!page.newest) throw ChatFailure(Problem.Server)
                save(page, hidden, joined, size)
            } catch (e: Exception) {
                ensureActive()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Storage
                if (problem == Problem.Credentials || problem == Problem.Forbidden) {
                    disconnect(denied = true)
                } else mutable.value = mutable.value.copy(busy = false, problem = problem, size = size ?: previous.size)
            } finally {
                if (recent === pending) recent = null
            }
        }
    }

    private suspend fun save(page: Page, hidden: Set<Long>, joined: Map<Long, Subscription>, size: OfflineSize) {
        val label = emptyLabel
        val visibility = policies
        val copy = withContext(Dispatchers.Default) { OfflineCopy.capture(page.messages, hidden, label, now(), joined, visibility, size) }
        writes.withLock { storage?.save?.invoke(size, copy) }
        currentCoroutineContext().ensureActive()
        mutable.value = OfflineState(size, copy)
    }
}
