package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class OlderEnd { Oldest, Restricted, Full }

data class OlderPage(val before: Long, val added: Int, val end: OlderEnd? = null)
data class OlderState(val connected: Boolean = false, val boundary: OlderEnd? = null, val loading: String? = null,
                      val pages: Map<String, OlderPage> = emptyMap(), val failure: Pair<String, Problem>? = null,
                      val refreshFailed: Boolean = false, val removalFailed: String? = null)

/** Across a refresh retain only the selection. All text and destinations must come from the new response. */
internal class EarlierSelection(copy: OfflineCopy) {
    private val savedAt = copy.savedAt
    private val keys = copy.rows.take(copy.olderCount).associate { it.id to it.key }

    suspend fun refresh(client: ChatClient, before: Long, now: Long): List<Message> {
        if (now < savedAt || now - savedAt >= OfflineCopy.lifetime) return emptyList()
        val ids = keys.keys.filterTo(mutableSetOf()) { it in 1 until before }
        if (ids.isEmpty()) return emptyList()
        return client.messagesById(ids).filter { it.id in ids && keys[it.id] == it.conversation.key }.sortedBy { it.id }
    }
}

/** Only explicit requests can extend a live copy. Cursors and read changes never go to disk. */
internal class OlderMessages(private val client: ChatClient, private val scope: CoroutineScope, private val cache: WorkspaceCache?,
                             private val current: StateFlow<OfflineState>, private val now: () -> Long, private val denied: () -> Unit) {
    private val mutable = MutableStateFlow(OlderState())
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var reads: MutableList<MessageUpdate.Flags>? = null

    fun reset(connected: Boolean) {
        request?.cancel()
        request = null
        reads = null
        mutable.value = OlderState(connected)
    }

    fun disconnect() {
        // A validated page already being written can finish alongside queued live updates.
        if (reads != null) reset(false) else mutable.value = mutable.value.copy(connected = false)
    }

    fun boundary(end: OlderEnd?) {
        mutable.value = mutable.value.copy(boundary = end)
    }

    fun refreshFailed() {
        mutable.value = mutable.value.copy(refreshFailed = true)
    }

    fun remove(key: String, save: suspend () -> Unit) {
        request = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                save()
                ensureActive()
                val state = mutable.value
                // Removing one conversation can free the shared text budget for another.
                val pages = state.pages.filter { (chat, page) -> chat != key && page.end != OlderEnd.Full }
                mutable.value = state.copy(pages = pages, failure = state.failure?.takeUnless { it.first == key },
                    removalFailed = null, refreshFailed = false)
            } catch (_: Exception) {
                ensureActive()
                mutable.value = mutable.value.copy(removalFailed = key)
            }
        }
    }

    fun retain(copy: OfflineCopy) {
        val state = mutable.value
        if (state.pages.isEmpty()) return
        val pages = state.pages.filterKeys { it in copy.destinations }
        if (pages.size != state.pages.size) mutable.value = state.copy(pages = pages)
    }

    fun receive(updates: List<MessageUpdate>) {
        val pending = reads ?: return
        for (change in updates) if (change is MessageUpdate.Flags && change.flag == MessageUpdate.Flag.Read) {
            if (change.all) pending.clear()
            pending.add(change)
            if (pending.size > 2 * OfflineCopy.olderLimit) {
                request?.cancel()
                reads = null
                val key = mutable.value.loading ?: return
                mutable.value = mutable.value.copy(loading = null, failure = key to Problem.Server)
                return
            }
        }
    }

    fun fetch(copy: OfflineCopy, key: String, oldest: Long, muted: Set<Long>, joined: Map<Long, Subscription>,
              policies: Map<String, TopicVisibility>, label: String?, save: suspend (OfflineCopy) -> Unit) {
        val chat = copy.destinations[key] ?: return
        val state = mutable.value
        val page = state.pages[key]
        val remaining = OfflineCopy.olderLimit - copy.olderCount
        if (!state.connected || state.boundary != null || state.loading != null || page?.end != null || remaining <= 0 || !copy.available(now())) return
        val anchor = page?.before ?: oldest
        // After a refresh, a gap may have opened between Recent and the saved IDs.
        // Read from the current boundary and count only previously unsaved rows.
        val existing = copy.rows.take(copy.olderCount).filter { it.key == key && it.id < anchor }.mapTo(mutableSetOf()) { it.id }
        val limit = remaining + existing.size
        val changes = mutableListOf<MessageUpdate.Flags>()
        reads = changes
        mutable.value = state.copy(loading = key, failure = null)
        request = scope.launch {
            try {
                val response = cache?.before(chat, anchor, limit) ?: client.messages(Feed.Chat(chat), Position.Before(anchor), limit)
                ensureActive()
                val rows = response.messages.dropLastWhile { it.id == anchor }
                if (rows.size > limit || rows.any { it.id <= 0 || it.id >= anchor || it.conversation.key != key } ||
                    rows.zipWithNext().any { (a, b) -> a.id >= b.id }) throw ChatFailure(Problem.Server)
                var full = false
                val earlier = withContext(Dispatchers.Default) {
                    OfflineCopy.capture(rows.filterNot { it.id in existing }, muted, label, copy.savedAt, joined, policies,
                        organization = client.webOrigin.removePrefix("https://"), onFull = { full = true })
                }
                // Live arrivals can keep advancing Recent during the GET. Merge into the
                // newest copy, replay intervening read flags and keep its capture time.
                val latest = current.first { !it.busy }
                val base = latest.copy ?: throw ChatFailure(Problem.Network)
                if (latest.problem != null) throw ChatFailure(latest.problem)
                if (!base.available(now()) || key !in base.destinations || !mutable.value.connected) throw ChatFailure(Problem.Network)
                val savedIds = base.rows.take(base.olderCount).mapTo(mutableSetOf()) { it.id }
                if (earlier.rows.any { it.id in savedIds }) throw ChatFailure(Problem.Server)
                reads = null
                val extended = base.extend(earlier.withReads(changes).rows, base.destinations)
                val added = extended.olderCount - base.olderCount
                if (added > 0) save(extended)
                ensureActive()
                val end = when {
                    full || added < earlier.rows.size -> OlderEnd.Full
                    response.historyLimited && response.oldest -> OlderEnd.Restricted
                    response.oldest || rows.isEmpty() -> OlderEnd.Oldest
                    else -> null
                }
                val result = OlderPage(rows.firstOrNull()?.id ?: anchor, added, end)
                mutable.value = mutable.value.copy(loading = null, pages = mutable.value.pages + (key to result))
            } catch (e: Exception) {
                ensureActive()
                reads = null
                val problem = (e as? ChatFailure)?.problem ?: Problem.Storage
                if (problem == Problem.Credentials || problem == Problem.Forbidden) denied()
                else mutable.value = mutable.value.copy(loading = null, failure = key to problem)
            }
        }
    }
}
