package chat.rill.core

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
    private val insert: (SavedText.Draft) -> Unit,
) {
    private val mutable = MutableStateFlow<LibraryState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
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

    fun refresh() = run { state ->
        cache.saved.remove(state.kind)
        val queue = cache.queue
        val entries = client.saved(state.kind)
        currentCoroutineContext().ensureActive()
        if (!stale && queue != null && queue === cache.queue && entries.size <= 1_000 &&
            entries.sumOf { it.text.length.toLong() } <= 1_000_000) cache.saved[state.kind] = entries
        state.copy(entries = entries)
    }

    internal fun apply(changes: Set<Change>) {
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
        cache.saved.remove(state.kind)
        if (!features().available(state.kind) && state.editing == null) return close()
        stale = true
        refreshIfReady()
    }

    private fun refreshIfReady() {
        val state = mutable.value ?: return
        if (stale && !state.busy && state.editing == null) {
            stale = false
            refresh()
        }
    }

    fun edit(entry: SavedText) {
        if (!features().editable(entry) || mutable.value?.busy == true || mutable.value?.let { it.kind != entry.kind } == true) return
        if (entry is SavedText.Draft && entry != mutable.value?.editing) bind(entry)
        mutable.value = (mutable.value ?: LibraryState(entry.kind)).copy(editing = entry, problem = null)
    }

    fun back() {
        val state = mutable.value ?: return
        if (state.editing != null && state.busy) return
        if (state.editing != null && (state.entries.isNotEmpty() || stale)) {
            bind(null)
            mutable.value = state.copy(editing = null, problem = null)
            refreshIfReady()
        } else close()
    }

    fun use(entry: SavedText.Draft) {
        val state = mutable.value ?: return
        if (!features().serverDrafts || state.busy || state.editing != null || state.problem != null || entry !in state.entries) return
        close()
        insert(entry)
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

    fun remove(entry: SavedText) = run { state ->
        if (entry !in state.entries) return@run state
        cache.saved.remove(entry.kind)
        client.delete(entry.kind, requireNotNull(entry.id))
        if (entry is SavedText.Draft) draftsChanged()
        state.copy(entries = state.entries.filterNot { it.id == entry.id })
    }

    private fun run(block: suspend (LibraryState) -> LibraryState) {
        val state = mutable.value?.takeUnless { it.busy }?.copy(problem = null) ?: return
        if (!features().available(state.kind)) return close()
        mutable.value = state.copy(busy = true)
        request = scope.launch {
            try {
                val next = block(state)
                ensureActive()
                if (next.editing == null) bind(null)
                mutable.value = next.copy(target = mutable.value?.target)
                refreshIfReady()
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(target = mutable.value?.target, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
