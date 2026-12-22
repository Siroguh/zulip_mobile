package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Local text and explicit file choices. Never persist HTML or download URLs. */
data class OfflineRow(val id: Long, val key: String, val title: String, val sender: String,
                      val timestamp: Long, val text: String, val unread: Boolean, val files: List<OfflineAttachment> = emptyList(),
                      val blocks: List<Block> = emptyList(), val widget: MessageWidget? = null) {
    val summary by lazy { if (blocks.isEmpty()) listOf(Run(text)) else blocks.summaryRuns() }
}

enum class OfflineSize(val limit: Int) { Small(75), Medium(250), Large(500) }

data class OfflineCopy(val savedAt: Long, val rows: List<OfflineRow>,
                       val destinations: Map<String, Conversation> = emptyMap(), val olderCount: Int = 0,
                       val place: ReadingPlace = ReadingPlace()) {
    fun available(now: Long) = now >= savedAt && now - savedAt < lifetime

    internal fun withoutEarlier(key: String): OfflineCopy {
        val kept = rows.take(olderCount).filterNot { it.key == key }
        if (kept.size == olderCount) return this
        val recent = rows.drop(olderCount)
        val targets = if (recent.any { it.key == key }) destinations else destinations - key
        return copy(rows = kept + recent, destinations = targets, olderCount = kept.size)
    }

    // Earlier messages precede the entire raw Recent window, including hidden rows.
    // Never evict a recent message or renew its expiry to make room for more context.
    internal fun extend(earlier: List<OfflineRow>, chats: Map<String, Conversation>): OfflineCopy {
        if (earlier.isEmpty()) return this
        var space = budget - rows.sumOf { it.cost() } - destinations.values.sumOf { it.cost() }
        val targets = destinations.toMutableMap()
        val added = earlier.asReversed().take(olderLimit - olderCount).takeWhile { row ->
            val chat = chats.getValue(row.key)
            space -= row.cost() + if (row.key in targets) 0 else chat.cost()
            if (space >= 0) targets.putIfAbsent(row.key, chat)
            space >= 0
        }
        if (added.isEmpty()) return this
        return copy(rows = (added + rows.take(olderCount)).sortedBy { it.id } + rows.drop(olderCount),
            destinations = targets, olderCount = olderCount + added.size)
    }

    companion object {
        const val lifetime = 86_400L
        const val olderLimit = 75
        private const val budget = 128 * 1024
        private fun OfflineRow.cost() = text.length + title.length + key.length + sender.length + presentationCost() +
            files.sumOf { it.name.length + it.fingerprint.length + it.path.orEmpty().length }
        private fun Conversation.cost() = when (this) {
            is Conversation.Thread -> channel.name.length + topic.length
            is Conversation.Direct -> people.sumOf { it.name.length }
        }
        /** Reuse unchanged sanitized rows. A move of a manually saved older message
         * never transfers that selection (or a saved upload) to another conversation. */
        internal fun revise(previous: OfflineCopy, changed: Set<Long>, fresh: OfflineCopy, ids: List<Long>): OfflineCopy {
            val known = previous.rows.associateBy { it.id }
            val replacements = fresh.rows.associateBy { it.id }
            val destinations = previous.destinations + fresh.destinations
            fun row(id: Long) = if (id in changed) replacements[id] else known[id]
            var space = budget
            val chats = mutableMapOf<String, Conversation>()
            val rows = ids.asReversed().mapNotNull(::row).takeWhile { value ->
                val chat = destinations.getValue(value.key)
                space -= value.cost() + if (value.key in chats) 0 else chat.cost()
                if (space >= 0) chats[value.key] = chat
                space >= 0
            }.reversed()
            val older = previous.rows.take(previous.olderCount).mapNotNull { old -> row(old.id)?.takeIf { it.key == old.key } }
            val result = OfflineCopy(previous.savedAt, rows, chats).extend(older, destinations)
            return FileSelection(previous).restore(result)
        }
        internal fun capture(messages: List<Message>, muted: Set<Long>, emptyTopic: String?, now: Long,
                             subscriptions: Map<Long, Subscription>, policies: Map<String, TopicVisibility>,
                             size: OfflineSize = OfflineSize.Small, previous: OfflineCopy? = null,
                             oldest: Long = 0, organization: String = "", onFull: () -> Unit = {}): OfflineCopy {
            var remaining = budget
            val destinations = mutableMapOf<String, Conversation>()
            val rows = buildList<OfflineRow> {
                fun keep(row: OfflineRow, chat: Conversation): Boolean {
                    remaining -= row.cost() + if (row.key in destinations) 0 else chat.cost()
                    if (remaining < 0) {
                        onFull()
                        return false
                    }
                    destinations.putIfAbsent(row.key, chat)
                    add(row)
                    return true
                }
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
                    val text = message.visibleText()
                    if (text.isBlank()) continue
                    val row = OfflineRow(message.id, chat.key, title, message.sender.name, message.timestamp, text, message.unread,
                        message.offlineAttachments(organization), message.offlineBlocks(), message.widget?.offlineSnapshot())
                    if (!keep(row, chat)) return@buildList
                }
                if (previous != null) for (row in previous.rows.drop(previous.olderCount).asReversed()) {
                    if (row.id < oldest || !keep(row, previous.destinations.getValue(row.key))) break
                }
            }
            val recent = OfflineCopy(now, rows.reversed(), destinations)
            return if (previous == null || previous.olderCount == 0) recent
                else recent.extend(previous.rows.take(previous.olderCount), previous.destinations)
        }
    }
}

internal fun OfflineCopy.withReads(reads: List<MessageUpdate.Flags>): OfflineCopy {
    if (reads.isEmpty()) return this
    val changed = rows.map { row ->
        val flag = reads.lastOrNull { it.all || row.id in it.ids } ?: return@map row
        if (row.unread == !flag.enabled) row else row.copy(unread = !flag.enabled)
    }
    return if (changed == rows) this else copy(rows = changed)
}

private fun OfflineCopy.advance(ids: List<Long>, batch: List<MessageUpdate>, size: OfflineSize,
                                muted: Set<Long>, joined: Map<Long, Subscription>, label: String?,
                                policies: Map<String, TopicVisibility>, organization: String): Pair<List<Long>, OfflineCopy>? {
    val arrivals = mutableMapOf<Long, Message>()
    val reads = mutableListOf<MessageUpdate.Flags>()
    for (update in batch) when (update) {
        is MessageUpdate.New -> {
            val message = update.message
            // A snapshot can race ahead of the queue. Never replace its content with
            // an older echo or guess where a missing earlier message belonged.
            if (message.id in ids) continue
            if (message.id <= (ids.lastOrNull() ?: 0L)) return null
            arrivals.putIfAbsent(message.id, message)
        }
        is MessageUpdate.Flags -> {
            reads += update
            arrivals.replaceAll { _, message -> message.apply(update) }
        }
        is MessageUpdate.React -> Unit
        is MessageUpdate.Edit, is MessageUpdate.Delete -> return null // handled by revise before queuing arrivals
    }
    val previous = withReads(reads)
    if (arrivals.isEmpty()) return ids to previous
    val messages = arrivals.values.sortedBy { it.id }
    val window = (ids + messages.map { it.id }).takeLast(size.limit)
    return window to OfflineCopy.capture(messages, muted, label, savedAt, joined, policies, size, previous, window.first(), organization)
}

/** A null size disables storage. A size without a copy keeps the choice across invalidations. */
class OfflineStorage(val size: OfflineSize?, val restore: suspend () -> OfflineCopy? = { null },
                     val files: OfflineFiles, val hasFiles: Boolean = false,
                     val save: suspend (size: OfflineSize?, copy: OfflineCopy?) -> Unit)
data class OfflineState(val size: OfflineSize?, val copy: OfflineCopy? = null, val busy: Boolean = false, val problem: Problem? = null) {
    val enabled get() = size != null
}

/** A fresh Recent response seeds the copy. Only complete live batches can advance it. */
class OfflineHistory internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val storage: OfflineStorage?, private val cache: WorkspaceCache? = null,
                                          private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {
    private val mutable = MutableStateFlow(OfflineState(storage?.size))
    val state = mutable.asStateFlow()
    private val writes = Mutex()
    private var place = ReadingPlace()
    private var bookmark: Job? = null

    private fun OfflineCopy.positioned(): OfflineCopy {
        val next = this@OfflineHistory.place.takeIf { it.validIn(this) } ?: ReadingPlace()
        return if (place == next) this else copy(place = next)
    }

    /** Coalesce scrolling and navigation. Never restore an invalidated copy or renew its lifetime. */
    internal fun remember(next: ReadingPlace, immediate: Boolean) {
        if (storage == null || !mutable.value.enabled || next == place && (!immediate || bookmark?.isActive != true)) return
        place = next
        bookmark?.cancel()
        bookmark = scope.launch {
            if (!immediate) delay(900)
            try {
                mutable.first { !it.busy }
                writes.withLock {
                    val state = mutable.value
                    val copy = state.copy ?: return@withLock
                    if (!state.busy && state.problem == null && copy.available(now())) storage.save(state.size, copy.positioned())
                }
            } catch (_: Exception) {
                ensureActive() // A failed bookmark must not disable offline reading.
            }
        }
    }
    private var request: Job? = null
    private var recent: CompletableDeferred<Page>? = null
    // Count even invisible arrivals toward the selected Recent window. Keep only IDs,
    // never the hidden messages, and discard this index with its live queue.
    private var window = emptyList<Long>()
    private var queuedUpdates: MutableList<MessageUpdate>? = null
    private var muted: Set<Long>? = null
    private var subscriptions: Map<Long, Subscription>? = null
    private var policies = emptyMap<String, TopicVisibility>()
    private var emptyLabel: String? = null
    private var connected = false
    private val earlier = OlderMessages(client, scope, cache, state, now) { disconnect(denied = true) }
    val older = earlier.state
    val keepsEarlier get() = client.supportsMessageIds
    private var restore = storage?.takeIf { it.size != null }?.restore
    private var selection: EarlierSelection? = null
    private var selectedFiles: FileSelection? = null
    private var retainedFiles: Set<java.util.UUID>? = if (storage?.hasFiles == true) null else emptySet()
    val files: OfflineFiles get() = checkNotNull(storage).files
    private val organization = client.webOrigin.removePrefix("https://")
    val transfers = OfflineTransfers(client, scope, state, now, { connected }) { next, payload ->
        writeSelection(requireNotNull(mutable.value.size), next, optimistic = payload == null, payload = payload)
    }

    private suspend fun persist(size: OfflineSize, copy: OfflineCopy) {
        storage?.save?.invoke(size, copy.positioned())
        val ids = copy.savedFiles.mapTo(mutableSetOf()) { it.id }
        if (ids != retainedFiles) {
            files.retain(ids)
            retainedFiles = ids
        }
    }

    // The vault has already decrypted this slot on launch. Retain just the IDs
    // needed for revalidation, never publish cached text as a current snapshot.
    internal fun resume(copy: OfflineCopy) {
        restore = null
        place = copy.place
        selectedFiles = FileSelection(copy)
        if (copy.olderCount > 0) selection = EarlierSelection(copy)
    }

    // Capture this receiver before starting a foreground request. An event that
    // invalidates its result will also replace the receiver.
    internal fun receiver(): ((Page) -> Unit)? = recent?.let { pending -> { page -> pending.complete(page) } }

    internal fun disconnect(denied: Boolean = false) {
        connected = false
        earlier.disconnect()
        transfers.reset(disconnected = true)
        muted = null
        if (denied) mutable.value.size?.let { replace(it, fetch = false, forget = true) }
    }

    internal fun apply(changes: Set<Change>, workspace: Workspace) {
        if (Change.Disconnected in changes || Change.AccessDenied in changes) {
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
        val before = policies
        policies = workspace.policies
        emptyLabel = workspace.topicRules.emptyLabel
        val size = mutable.value.size ?: return
        val updates = changes.filterIsInstance<Change.MessageUpdates>().singleOrNull()?.items
        val flags = updates?.filterIsInstance<MessageUpdate.Flags>()
        val contentChanged = (Change.History in changes && flags == null) || flags.orEmpty().any { it.flag == MessageUpdate.Flag.Collapsed }
        if (contentChanged || changes.any { it == Change.Registered || it == Change.Channels || it == Change.AccountChanged ||
                it == Change.People || it == Change.Groups || it is Change.Retention || it is Change.MutedUsers || it is Change.TopicMoves && updates == null ||
                it is Change.Subscriptions || it is Change.Visibility && it.affectsCopy(before) }) {
            replace(size, fetch = true)
            return
        }
        if (Change.NewMessage in changes && updates.orEmpty().none { it is MessageUpdate.New }) {
            replace(size, fetch = true, invalidate = false)
            return
        }
        if (updates != null && updates.hasRevisions()) {
            revise(size, workspace, updates)
            return
        }
        val live = updates.orEmpty().filter { it is MessageUpdate.New || it is MessageUpdate.Flags && it.flag == MessageUpdate.Flag.Read }
        if (live.isNotEmpty()) update(live)
    }

    private fun revise(size: OfflineSize, workspace: Workspace, updates: List<MessageUpdate>) {
        val state = mutable.value
        val copy = state.copy
        val hidden = muted
        val joined = subscriptions
        if (copy == null || hidden == null || joined == null || !connected || !copy.available(now()) ||
            state.busy || state.problem != null || transfers.state.value?.busy == true || older.value.loading != null)
            return replace(size, fetch = true)
        val changed = mutableSetOf<Long>()
        val ids = window.toMutableSet()
        val deleted = mutableSetOf<Long>()
        for (update in updates) when (update) {
            is MessageUpdate.New -> if (ids.add(update.message.id)) {
                if (update.message.id <= (window.lastOrNull() ?: 0L)) return replace(size, fetch = true)
                changed.add(update.message.id)
            }
            is MessageUpdate.Edit -> changed.addAll(update.move?.ids ?: setOf(update.id))
            is MessageUpdate.Delete -> { ids.removeAll(update.ids); deleted.addAll(update.ids) }
            else -> Unit
        }
        val next = ids.sorted().takeLast(size.limit)
        val saved = copy.rows.mapTo(mutableSetOf()) { it.id }
        val reads = updates.filterIsInstance<MessageUpdate.Flags>().filter { it.flag == MessageUpdate.Flag.Read }
        if (next == window && changed.none { it in saved || it in ids } && deleted.none { it in saved }) {
            if (reads.isNotEmpty()) update(reads)
            return
        }
        val bookmarkId = place.message
        if (bookmarkId != null && updates.any { it is MessageUpdate.Edit && it.move?.ids?.contains(bookmarkId) == true ||
                it is MessageUpdate.Delete && bookmarkId in it.ids }) place = place.copy(message = null)
        val originals = changed.mapNotNull { id ->
            if (id in deleted || id !in saved && id !in window) return@mapNotNull null
            workspace.messages.messageById(id) ?: cache?.message(id) ?: if (id in saved) return replace(size, fetch = true) else null
        }
        val rows = originals.sortedBy { it.id }.updated(Feed.Recent, updates, tail = true).map { if (it.match == null) it else it.copy(match = null) }
        val before = copy.withReads(reads)
        val label = emptyLabel
        val visibility = policies
        val queue = mutableListOf<MessageUpdate>()
        queuedUpdates = queue
        mutable.value = OfflineState(size, busy = true)
        request = scope.launch {
            try {
                val updated = withContext(Dispatchers.Default) {
                    val fresh = OfflineCopy.capture(rows, hidden, label, copy.savedAt, joined, visibility, OfflineSize.Large,
                        organization = organization)
                    OfflineCopy.revise(before, changed + deleted, fresh, next)
                }
                writes.withLock { persist(size, updated) }
                ensureActive()
                if (next.firstOrNull() != window.firstOrNull()) earlier.boundary(null)
                earlier.retain(updated)
                window = next
                mutable.value = OfflineState(size, updated)
                queuedUpdates = null
                if (queue.isNotEmpty()) update(queue)
            } catch (_: Exception) {
                ensureActive()
                replace(size, fetch = true)
            }
        }
    }

    // Zulip can auto-follow a visible topic on the first reply. Only crossing the
    // effective mute boundary changes which messages can be kept on this device.
    private fun Change.Visibility.affectsCopy(before: Map<String, TopicVisibility>): Boolean {
        val joined = subscriptions ?: return true
        return topics.any { topic ->
            val channel = joined[topic.channel]?.channel ?: return@any true
            val chat = Conversation.Thread(channel, topic.name)
            val wasMuted = chat.visibility(before, joined) == TopicVisibility.Muted
            wasMuted != (chat.visibility(policies, joined) == TopicVisibility.Muted)
        }
    }

    internal fun confirmed(update: MessageUpdate.Flags) {
        if (update.flag == MessageUpdate.Flag.Read && connected && (mutable.value.copy != null || recent != null || queuedUpdates != null))
            update(listOf(update))
    }

    private fun update(updates: List<MessageUpdate>) {
        earlier.receive(updates)
        val state = mutable.value
        val size = state.size ?: return
        if (state.copy == null && queuedUpdates != null) {
            val queue = requireNotNull(queuedUpdates)
            if (queue.size + updates.size > 2 * size.limit) replace(size, fetch = true) else queue.addAll(updates)
            return
        }
        val copy = state.copy
        // A pending Recent request may predate this batch. Replace its receiver so a
        // late response cannot overwrite newer arrivals or read flags.
        val hidden = muted
        val joined = subscriptions
        if (!connected || hidden == null || joined == null || recent != null || state.problem != null ||
            copy == null || !copy.available(now()) || updates.size + queuedUpdates.orEmpty().size > 2 * size.limit) {
            replace(size, fetch = true, invalidate = false)
            return
        }
        // While rendering on a worker, keep subsequent batches in event order. A
        // read-only change outside that interval can still publish immediately.
        queuedUpdates?.let { it.addAll(updates); return }
        val arrivals = updates.any { it is MessageUpdate.New }
        val initial = if (arrivals) copy else copy.withReads(updates.filterIsInstance<MessageUpdate.Flags>())
        if (!arrivals && initial === copy) return
        val queue = if (arrivals) updates.toMutableList() else mutableListOf()
        if (arrivals) queuedUpdates = queue
        request?.cancel()
        mutable.value = OfflineState(size, initial, busy = true)
        request = scope.launch {
            var updated = initial
            try {
                while (queue.isNotEmpty()) {
                    val batch = queue.toList()
                    queue.clear()
                    val ids = window
                    val label = emptyLabel
                    val visibility = policies
                    val result = withContext(Dispatchers.Default) {
                        updated.advance(ids, batch, size, hidden, joined, label, visibility, organization)
                    }
                    ensureActive()
                    if (result == null || !updated.available(now())) {
                        replace(size, fetch = true, invalidate = false)
                        return@launch
                    }
                    if (ids.firstOrNull() != result.first.firstOrNull()) earlier.boundary(null)
                    window = result.first
                    updated = result.second
                }
                queuedUpdates = null
                if (arrivals) earlier.retain(updated)
                mutable.value = OfflineState(size, updated, busy = true)
                if (state.busy || updated != copy) writes.withLock { persist(size, updated) }
                ensureActive()
                mutable.value = OfflineState(size, updated)
            } catch (_: Exception) {
                ensureActive()
                queuedUpdates = null
                mutable.value = OfflineState(size, updated, problem = Problem.Storage)
            }
        }
    }

    internal fun mutesChanged(ids: Set<Long>) {
        if (muted == ids) return
        if (muted != null) muted = ids
        mutable.value.size?.let { replace(it, fetch = connected) }
    }

    fun enable(size: OfflineSize = mutable.value.size ?: OfflineSize.Small) {
        replace(size, fetch = true, invalidate = size != mutable.value.size, explicit = true)
    }
    fun remove() = replace(null, fetch = false, forget = true)

    fun saveOlder(copy: OfflineCopy, key: String) {
        val current = mutable.value
        val size = current.size ?: return
        if (!connected || current.copy !== copy || current.busy || current.problem != null) return
        earlier.fetch(copy, key, window.firstOrNull() ?: return, muted ?: return, subscriptions ?: return,
            policies, emptyLabel) { extended -> writeSelection(size, extended) }
    }

    fun removeOlder(copy: OfflineCopy, key: String) {
        val current = mutable.value
        val size = current.size ?: return
        if (!connected || current.copy !== copy || current.busy || current.problem != null ||
            older.value.loading != null || !copy.available(now())) return
        val reduced = copy.withoutEarlier(key)
        if (reduced === copy) return
        earlier.remove(key) {
            writeSelection(size, reduced, optimistic = true)
            selection = null
        }
    }

    // Keep live changes ordered across the storage write, even if it rolls back.
    private suspend fun writeSelection(size: OfflineSize, next: OfflineCopy, optimistic: Boolean = false,
                                       payload: Pair<OfflineBlob, ByteArray>? = null) {
        val before = mutable.value
        val queue = mutableListOf<MessageUpdate>()
        queuedUpdates = queue
        mutable.value = before.copy(copy = if (optimistic) next else before.copy, busy = true)
        try {
            writes.withLock {
                if (payload != null) {
                    retainedFiles = null
                    files.put(payload.first, payload.second)
                }
                currentCoroutineContext().ensureActive()
                persist(size, next)
            }
            currentCoroutineContext().ensureActive()
            mutable.value = OfflineState(size, next)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (payload != null) try {
                writes.withLock { files.retain(before.copy?.savedFiles.orEmpty().mapTo(mutableSetOf()) { it.id }) }
            } catch (_: Exception) { currentCoroutineContext().ensureActive() }
            currentCoroutineContext().ensureActive()
            mutable.value = before
            throw e
        } finally {
            if (queuedUpdates === queue) {
                queuedUpdates = null
                if (queue.isNotEmpty()) update(queue)
            }
        }
    }

    private fun replace(size: OfflineSize?, fetch: Boolean, invalidate: Boolean = true, explicit: Boolean = false,
                        forget: Boolean = false) {
        earlier.reset(connected)
        transfers.reset()
        bookmark?.cancel()
        if (forget) place = ReadingPlace()
        request?.cancel()
        queuedUpdates = null
        window = emptyList()
        val previous = mutable.value
        if (forget) selectedFiles = null else if (previous.copy != null) selectedFiles = FileSelection(previous.copy)
        if (forget || connected && !keepsEarlier) {
            selection = null
            if (forget || storage?.hasFiles != true) restore = null
        } else if (previous.copy != null && previous.copy.olderCount > 0) {
            selection = EarlierSelection(previous.copy)
        }
        val pending = CompletableDeferred<Page>()
        recent = pending.takeIf { fetch }
        mutable.value = OfflineState(size, previous.copy.takeUnless { invalidate }, busy = true)
        request = scope.launch {
            try {
                if (invalidate || previous.copy == null) writes.withLock {
                    restore?.let { read ->
                        val saved = read()
                        ensureActive()
                        selection = saved?.takeIf { keepsEarlier && it.olderCount > 0 }?.let(::EarlierSelection)
                        selectedFiles = saved?.let(::FileSelection)
                        restore = null
                    }
                    storage?.save?.invoke(size, null)
                    if (forget) {
                        storage?.files?.retain(emptySet())
                        retainedFiles = emptySet()
                    }
                }
                ensureActive()
                if (!fetch || size == null) {
                    mutable.value = OfflineState(size)
                    return@launch
                }
                val hidden = muted ?: throw ChatFailure(Problem.Network)
                if (!connected) throw ChatFailure(Problem.Network)
                // Queue events can also start a foreground refresh. A tap in Settings
                // starts no such request, so use an available page or fetch immediately.
                val recentPage = when {
                    pending.isCompleted -> pending.await()
                    !explicit -> withTimeoutOrNull(750) { pending.await() }
                    !previous.enabled -> cache?.recent
                    else -> null
                }
                if (!connected) throw ChatFailure(Problem.Network)
                val joined = subscriptions ?: client.subscriptions().associateBy { it.channel.id }
                ensureActive()
                subscriptions = joined
                val page = completeRecent(recentPage, size.limit)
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

    private suspend fun completeRecent(tail: Page?, limit: Int): Page {
        if (tail == null || !tail.newest || tail.messages.isEmpty() && !tail.oldest)
            return client.messages(Feed.Recent, Position.Latest, limit)
        val missing = limit - tail.messages.size
        if (tail.oldest || missing <= 0) return tail
        val anchor = tail.messages.first().id
        val previous = client.messages(Feed.Recent, Position.Before(anchor), missing)
        currentCoroutineContext().ensureActive()
        // Older servers can include the anchor. Keep the queue's newer copy of it.
        val older = previous.messages.dropLastWhile { it.id == anchor }
        if (older.any { it.id >= anchor } || older.zipWithNext().any { (a, b) -> a.id >= b.id } ||
            !previous.oldest && older.size < missing) return client.messages(Feed.Recent, Position.Latest, limit)
        return Page(older + tail.messages, previous.oldest, historyLimited = previous.historyLimited)
    }

    private suspend fun save(page: Page, hidden: Set<Long>, joined: Map<Long, Subscription>, size: OfflineSize) {
        val label = emptyLabel
        val visibility = policies
        val ids = page.messages.takeLast(size.limit).map { it.id }
        val atStart = page.oldest && page.messages.size <= size.limit
        val selected = if (atStart || ids.isEmpty()) null else selection
        val refreshed = try {
            selected?.refresh(client, ids.first(), now()).orEmpty()
        } catch (e: ChatFailure) {
            currentCoroutineContext().ensureActive()
            if (e.problem == Problem.Credentials || e.problem == Problem.Forbidden) throw e
            earlier.refreshFailed()
            emptyList()
        }
        currentCoroutineContext().ensureActive()
        if (!connected) throw ChatFailure(Problem.Network)
        val copy = withContext(Dispatchers.Default) {
            val recent = OfflineCopy.capture(page.messages, hidden, label, now(), joined, visibility, size, organization = organization)
            if (refreshed.isEmpty()) recent else {
                val extra = OfflineCopy.capture(refreshed, hidden, label, recent.savedAt, joined, visibility, organization = organization)
                recent.extend(extra.rows, extra.destinations)
            }
        }
        val restored = selectedFiles?.restore(copy) ?: copy
        writes.withLock { persist(size, restored) }
        currentCoroutineContext().ensureActive()
        selectedFiles = null
        if (!older.value.refreshFailed) selection = null
        window = ids
        if (atStart) earlier.boundary(if (page.historyLimited) OlderEnd.Restricted else OlderEnd.Oldest)
        mutable.value = OfflineState(size, restored)
    }
}
