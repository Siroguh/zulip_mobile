package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class CollectionKind { Drafts, Snippets }

sealed interface SavedText {
    val id: Long?
    val text: String
    val kind: CollectionKind

    data class Draft(override val id: Long?, override val text: String, val to: Conversation?, val timestamp: Long) : SavedText {
        override val kind get() = CollectionKind.Drafts
    }

    data class Snippet(override val id: Long?, override val text: String, val title: String) : SavedText {
        override val kind get() = CollectionKind.Snippets
    }
}

interface LibraryClient {
    suspend fun saved(kind: CollectionKind): List<SavedText>
    suspend fun save(entry: SavedText): Long
    suspend fun delete(kind: CollectionKind, id: Long)
}

data class LibraryState(
    val kind: CollectionKind,
    val entries: List<SavedText> = emptyList(),
    val editing: SavedText? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
)

/** Server copies are independent of unsent local text. Nothing is sent on insertion. */
class Library(private val client: LibraryClient, private val scope: CoroutineScope, private val insert: (SavedText) -> Unit) {
    private val mutable = MutableStateFlow<LibraryState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    fun close() {
        request?.cancel()
        stale = false
        mutable.value = null
    }

    fun open(kind: CollectionKind) {
        close()
        mutable.value = LibraryState(kind)
        refresh()
    }

    fun refresh() = run { state -> state.copy(entries = client.saved(state.kind)) }

    internal fun invalidate() {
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
        if (mutable.value?.busy == true) return
        mutable.value = (mutable.value ?: LibraryState(entry.kind)).copy(editing = entry, problem = null)
    }

    fun back() {
        val state = mutable.value ?: return
        if (state.editing != null && state.busy) return
        if (state.editing != null && (state.entries.isNotEmpty() || stale)) {
            mutable.value = state.copy(editing = null, problem = null)
            refreshIfReady()
        } else close()
    }

    fun use(entry: SavedText) {
        close()
        insert(entry)
    }

    fun save() = run { state ->
        val input = requireNotNull(state.editing)
        val entry = when (input) {
            is SavedText.Draft -> input.copy(timestamp = System.currentTimeMillis() / 1000)
            is SavedText.Snippet -> input.copy(title = input.title.trim())
        }
        val id = client.save(entry)
        val saved = when (entry) {
            is SavedText.Draft -> entry.copy(id = id)
            is SavedText.Snippet -> entry.copy(id = id)
        }
        state.copy(entries = listOf(saved) + state.entries.filterNot { it.id == id }, editing = null)
    }

    fun remove(entry: SavedText) = run { state ->
        client.delete(entry.kind, requireNotNull(entry.id))
        state.copy(entries = state.entries.filterNot { it.id == entry.id })
    }

    private fun run(block: suspend (LibraryState) -> LibraryState) {
        val state = mutable.value?.takeUnless { it.busy }?.copy(problem = null) ?: return
        mutable.value = state.copy(busy = true)
        request = scope.launch {
            try {
                val next = block(state)
                ensureActive()
                mutable.value = next
                refreshIfReady()
            } catch (e: Exception) {
                ensureActive()
                mutable.value = state.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
