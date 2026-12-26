package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class CollectionKind { Drafts, Snippets }

const val SNIPPET_TITLE_LIMIT = 60

private fun String.trimmedLength() = trim().let { it.codePointCount(0, it.length) }

/** Creation, editing and management shipped in separate server releases. */
data class SavedFeatures(val level: Int, val noteLimit: Int? = null, val messageLimit: Int = LEGACY_MESSAGE_LIMIT,
                         val serverDrafts: Boolean = true, val syncComposer: Boolean = false) {
    fun available(kind: CollectionKind) = when (kind) {
        CollectionKind.Drafts -> serverDrafts
        CollectionKind.Snippets -> level >= 297
    }
    fun editable(entry: SavedText) = available(entry.kind) && (entry is SavedText.Draft || entry.id == null || level >= 368)
    fun canSave(entry: SavedText) = editable(entry) && when (entry) {
        is SavedText.Draft -> entry.text.isNotBlank()
        is SavedText.Snippet -> entry.titleLength in 1..SNIPPET_TITLE_LIMIT && entry.contentLength in 1..messageLimit
    }
    val reminders get() = level >= 381
    val notes get() = level >= 415 && (noteLimit == null || noteLimit > 0)
    fun available(kind: ScheduleKind) = kind == ScheduleKind.Messages || level >= 399
    fun editable(item: Delivery) = item.target is DeliveryTarget.Message || reminders && item.id == null && (notes || item.content.isBlank())
    fun canSchedule(item: Delivery) = editable(item) && when (item.target) {
        is DeliveryTarget.Message -> item.content.messageLength() in 1..messageLimit
        is DeliveryTarget.Reminder -> noteLimit == null || item.content.isBlank() || item.content.codePointCount(0, item.content.length) <= noteLimit
    }
}

sealed interface SavedText {
    val id: Long?
    val text: String
    val kind: CollectionKind

    data class Draft(override val id: Long?, override val text: String, val to: Conversation?, val timestamp: Long) : SavedText {
        override val kind get() = CollectionKind.Drafts
        override fun toString() = "Draft(redacted)"
    }

    data class Snippet(override val id: Long?, override val text: String, val title: String) : SavedText {
        override val kind get() = CollectionKind.Snippets
        val titleLength get() = title.trimmedLength()
        val contentLength get() = text.trimmedLength()
    }
}

interface LibraryClient {
    suspend fun saved(kind: CollectionKind): List<SavedText>
    /** Destination IDs suffice for reconciliation; no user or channel directory is needed. */
    suspend fun draftSnapshot(): List<SavedText.Draft> = saved(CollectionKind.Drafts).map { it as SavedText.Draft }
    suspend fun save(entry: SavedText): Long
    suspend fun delete(kind: CollectionKind, id: Long)
}

/** A snippet opened from an editor belongs only to that selection and visit. */
data class SnippetTarget(val visit: Long, val editing: Long?, val selection: Selection)

data class LibraryState(
    val kind: CollectionKind,
    val entries: List<SavedText> = emptyList(),
    val editing: SavedText? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
    val target: SnippetTarget? = null,
    val destinationNotice: DraftDestinationNotice? = null,
    val draftSelection: DraftSelection? = null,
    val draftRemoval: DraftRemoval? = null,
) {
    fun filtered(query: String): List<SavedText> {
        if (kind != CollectionKind.Snippets || query.isBlank()) return entries
        val terms = query.trim().split(Regex("\\s+"))
        return entries.filterIsInstance<SavedText.Snippet>().filter { snippet ->
            terms.all { snippet.title.contains(it, ignoreCase = true) }
        }
    }
}

/** Server copies are independent of unsent local text. Nothing is sent on insertion. */
class Library internal constructor(
    private val client: LibraryClient, private val scope: CoroutineScope, private val features: () -> SavedFeatures,
    private val cache: WorkspaceCache = WorkspaceCache(), private val draftsChanged: () -> Unit = {},
    private val openComposer: OpenSavedComposer? = null,
    private val destinations: MessageQuotes? = null,
    private val prepareRemoval: suspend (SavedText.Draft) -> Boolean = { false },
    private val insert: (SavedText.Draft) -> Unit,
) {
    private val mutable = MutableStateFlow<LibraryState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var draftRevision = 0L
    var composer: SavedComposer? = null
        private set

    private fun bind(draft: SavedText.Draft?) {
        composer?.close()
        composer = draft?.let { original ->
            fun current() = (mutable.value?.takeUnless { it.busy }?.editing as? SavedText.Draft)?.takeIf {
                it.id == original.id && it.to == original.to && features().editable(it)
            }
            openComposer?.invoke(original.to, original.text, { current()?.text }) { text ->
                val state = mutable.value ?: return@invoke
                val entry = current() ?: return@invoke
                mutable.value = state.copy(editing = entry.copy(text = text), problem = null)
            }
        }
    }

    fun close() {
        if (destinations?.state?.value?.serverDraft != null) destinations.close()
        request?.cancel()
        bind(null)
        stale = false
        mutable.value = null
    }

    /** Zulip deletes the server copies without sending individual draft deletion events. */
    internal fun draftsDisabled() {
        cache.saved.remove(CollectionKind.Drafts)
        val state = mutable.value?.takeIf { it.kind == CollectionKind.Drafts } ?: return
        val edit = state.editing as? SavedText.Draft
        close()
        // Preserve unsaved text for copying. The old server ID is no longer valid, even if sync returns.
        if (edit != null) {
            val retained = edit.copy(id = null)
            bind(retained)
            mutable.value = LibraryState(CollectionKind.Drafts, editing = retained)
        }
    }

    fun open(kind: CollectionKind, target: SnippetTarget? = null) {
        if (target != null && kind != CollectionKind.Snippets) return
        if (!features().available(kind)) return
        close()
        val entries = cache.saved[kind]
        mutable.value = LibraryState(kind, entries.orEmpty(), target = target)
        if (entries == null) refresh()
    }

    fun refresh() = reload(null)

    private fun reload(notice: DraftDestinationNotice?) = run(notice) { state ->
        cache.saved.remove(state.kind)
        val queue = cache.queue
        val entries = client.saved(state.kind)
        currentCoroutineContext().ensureActive()
        val selection = if (state.kind == CollectionKind.Drafts) {
            val rows = entries.byDraftId()
            state.draftSelection?.takeIf { rows.isNotEmpty() && it.entries.matchDrafts(rows) }
        } else null
        if (!stale && queue != null && queue === cache.queue && entries.size <= 1_000 &&
            entries.sumOf { it.text.length.toLong() } <= 1_000_000) cache.saved[state.kind] = entries
        state.copy(entries = entries, draftSelection = selection)
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Disconnected in changes || Change.Registered in changes || Change.AccessDenied in changes) cancelDraftSelection()
        val open = mutable.value?.kind
        val destinations = changes.affectDestinations()
        if (destinations) cache.saved.remove(CollectionKind.Drafts)
        var refresh = Change.Registered in changes || destinations && open == CollectionKind.Drafts
        for (change in changes) if (change is Change.Saved) {
            cache.saved.remove(change.kind)
            if (change.kind == open) refresh = true
        }
        if (refresh) invalidate()
    }

    fun detach(target: SnippetTarget) {
        val state = mutable.value?.takeIf { it.target === target } ?: return
        if (state.editing != null) mutable.value = state.copy(target = null) else close()
    }

    internal fun invalidate() {
        val state = mutable.value ?: return
        if (state.kind == CollectionKind.Drafts) draftRevision++
        cache.saved.remove(state.kind)
        if (!features().available(state.kind) && state.editing == null) return close()
        stale = true
        refreshIfReady()
    }

    private fun refreshIfReady() {
        val state = mutable.value ?: return
        if (stale && !state.busy && state.editing == null) {
            stale = false
            reload(state.destinationNotice)
        }
    }

    fun edit(entry: SavedText) {
        if (mutable.value?.draftSelection != null) return
        if (!features().editable(entry) || mutable.value?.busy == true || mutable.value?.let { it.kind != entry.kind } == true) return
        // Text edits must not bypass destination review, including a stale row after a move.
        val state = mutable.value
        if (entry is SavedText.Draft && state != null && entry.id != null) {
            val source = state.editing ?: state.entries.singleOrNull { it.id == entry.id }
            if (source !is SavedText.Draft || source.copy(text = entry.text) != entry) return
        }
        if (entry is SavedText.Draft && entry != state?.editing) bind(entry)
        mutable.value = (state ?: LibraryState(entry.kind)).copy(editing = entry, problem = null,
            destinationNotice = null, draftRemoval = null)
    }

    fun back() {
        val state = mutable.value ?: return
        if (state.editing != null && state.busy || state.destinationNotice == DraftDestinationNotice.Saving) return
        if (state.draftSelection != null && !state.busy) {
            mutable.value = state.copy(draftSelection = null)
            return
        }
        if (state.editing != null && (state.entries.isNotEmpty() || stale)) {
            bind(null)
            mutable.value = state.copy(editing = null, problem = null)
            refreshIfReady()
        } else close()
    }

    fun use(entry: SavedText.Draft) {
        val state = mutable.value ?: return
        if (!features().serverDrafts || state.busy || state.editing != null || state.draftSelection != null ||
            state.problem != null || entry !in state.entries) return
        close()
        insert(entry)
    }

    fun changeDestination(entry: SavedText.Draft) {
        val state = mutable.value ?: return
        if (state.kind != CollectionKind.Drafts || state.busy || state.problem != null || state.editing != null || state.draftSelection != null ||
            entry.id == null || entry.id <= 0 || !features().serverDrafts || state.entries.singleOrNull { it.id == entry.id } != entry) return
        destinations?.chooseDraftDestination(entry)
    }

    fun saveDestination(review: QuotePanel) {
        val picker = destinations ?: return
        val original = review.serverDraft ?: return
        val to = review.destination ?: return
        val state = mutable.value ?: return
        if (picker.state.value !== review || review.step != QuoteStep.Review || review.busy || review.sameDestination ||
            state.kind != CollectionKind.Drafts || state.busy || state.editing != null || state.draftSelection != null) return
        picker.close()
        val queue = cache.queue
        run(DraftDestinationNotice.Saving) { before ->
            cache.saved.remove(CollectionKind.Drafts)
            val notice = when {
                queue == null || state.problem != null || '\u0000' in original.text -> DraftDestinationNotice.Blocked
                !original.matchesDraft(before.entries.singleOrNull { it.id == original.id } as? SavedText.Draft) -> DraftDestinationNotice.Changed
                else -> client.changeDraftDestination(original, to, picker) {
                    !stale && cache.queue === queue && features().serverDrafts
                }
            }
            currentCoroutineContext().ensureActive()
            draftsChanged()
            stale = true
            // A failed list refresh must not offer the old destination for editing or insertion.
            before.copy(entries = emptyList(), destinationNotice = notice, draftRemoval = null)
        }
    }

    internal fun pick(entry: SavedText.Snippet, target: SnippetTarget): Selection? {
        val state = mutable.value ?: return null
        if (state.target != target || state.busy || state.editing != null || state.problem != null ||
            entry.text.isBlank() || entry !in state.entries || !features().available(CollectionKind.Snippets)) return null
        close()
        return target.selection.insertSnippet(entry.text)
    }

    fun save() {
        val input = mutable.value?.editing ?: return
        if (!features().canSave(input) || composer?.inUse == true) return
        save(input)
    }

    private fun save(input: SavedText) = run { state ->
        val entry = when (input) {
            is SavedText.Draft -> input.copy(timestamp = System.currentTimeMillis() / 1000)
            is SavedText.Snippet -> input.copy(title = input.title.trim(), text = input.text.trim())
        }
        cache.saved.remove(entry.kind)
        val id = client.save(entry)
        if (entry is SavedText.Draft) draftsChanged()
        val saved = when (entry) {
            is SavedText.Draft -> entry.copy(id = id)
            is SavedText.Snippet -> entry.copy(id = id)
        }
        state.copy(entries = listOf(saved) + state.entries.filterNot { it.id == id }, editing = null)
    }

    internal fun cancelDraftSelection() {
        if (mutable.value?.draftSelection != null) close()
    }

    fun selectDrafts(displayed: LibraryState, ids: Set<Long>) {
        if (destinations?.state?.value?.serverDraft != null || mutable.value != displayed || displayed.kind != CollectionKind.Drafts || !features().serverDrafts ||
            displayed.busy || displayed.problem != null || displayed.editing != null || displayed.entries.isEmpty()) return
        val chosen = displayed.entries.byDraftId().filterKeys { it in ids }
        if (chosen.size != ids.size) return
        mutable.value = displayed.copy(draftSelection = DraftSelection(chosen), draftRemoval = null, destinationNotice = null)
    }

    fun removeDrafts(reviewed: DraftSelection) {
        val panel = mutable.value ?: return
        if (panel.draftSelection !== reviewed || reviewed.entries.isEmpty() || reviewed.deleting ||
            panel.busy || panel.problem != null || !features().serverDrafts) return
        val queue = cache.queue
        cache.saved.remove(CollectionKind.Drafts)
        mutable.value = panel.copy(draftSelection = DraftSelection(reviewed.entries, deleting = true))
        run { state ->
            val result = try {
                client.removeReviewedDrafts(reviewed, { cache.queue === queue && features().serverDrafts },
                    { draftRevision }, prepareRemoval)
            } finally {
                draftsChanged()
            }
            currentCoroutineContext().ensureActive()
            stale = true // Resolve the latest destinations and include arrivals even after partial success.
            val removed = reviewed.entries.keys.take(result.confirmed).toSet()
            state.copy(entries = state.entries.filterNot { it.id in removed }, draftSelection = null, draftRemoval = result)
        }
    }

    fun remove(entry: SavedText) {
        val panel = mutable.value ?: return
        if (panel.draftSelection != null || entry !in panel.entries) return
        if (entry is SavedText.Draft) {
            selectDrafts(panel, setOf(requireNotNull(entry.id)))
            mutable.value?.draftSelection?.let(::removeDrafts)
            return
        }
        run { state ->
            cache.saved.remove(entry.kind)
            client.delete(entry.kind, requireNotNull(entry.id))
            state.copy(entries = state.entries.filterNot { it.id == entry.id })
        }
    }

    private fun run(notice: DraftDestinationNotice? = null, block: suspend (LibraryState) -> LibraryState) {
        val state = mutable.value?.takeUnless { it.busy }?.copy(problem = null,
            destinationNotice = notice.takeUnless { it == DraftDestinationNotice.Saving }) ?: return
        if (!features().available(state.kind)) return close()
        mutable.value = state.copy(busy = true, destinationNotice = notice)
        request = scope.launch {
            try {
                val next = block(state)
                ensureActive()
                if (next.editing == null) bind(null)
                mutable.value = next.copy(target = mutable.value?.target)
                refreshIfReady()
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(target = mutable.value?.target, draftSelection = null,
                    problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
