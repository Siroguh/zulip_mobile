package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface ViewClient {
    suspend fun views(): List<NavigationView>
    suspend fun saveView(before: NavigationView?, after: NavigationView)
    suspend fun removeView(fragment: String)
}

data class ViewEditor(val original: NavigationView?, val input: NavigationView, val deleting: Boolean = false) {
    val normalized get() = input.copy(name = input.name?.trim())
}

data class ViewState(
    val configured: Map<String, NavigationView>? = null,
    val open: Boolean = false, val editor: ViewEditor? = null,
    val loading: Boolean = false, val saving: Boolean = false, val problem: Problem? = null,
) {
    val items get() = BuiltInView.entries.map { configured?.get(it.fragment) ?: NavigationView(it.fragment, true) } +
        configured.orEmpty().values.filter { it.builtIn == null }.sortedBy { it.name?.lowercase() }
    val duplicate get() = editor?.normalized?.let { input -> input.name != null && configured.orEmpty().values.any {
        it.fragment != input.fragment && it.name.equals(input.name, true)
    } } == true
    val valid get() = editor?.let { edit ->
        val view = edit.normalized
        !saving && (if (edit.deleting) edit.original != null else !duplicate &&
            (view.builtIn != null || !view.name.isNullOrBlank()) && view != edit.original &&
            (edit.original != null || view.builtIn == null || !view.pinned))
    } == true
}

/** Pinned shortcuts live outside the dialog. Reconcile remote edits after the local editor closes. */
class NavigationViews(private val client: ViewClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(ViewState())
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var request: Job? = null
    private var stale = false

    internal fun apply(change: Change.Views) {
        if (current.editor != null) { stale = true; return }
        val snapshot = change.snapshot
        if (snapshot == null) refresh() else {
            request?.cancel()
            current = current.copy(configured = snapshot.associateBy { it.fragment }, loading = false, problem = null)
        }
    }

    fun refresh() {
        if (current.editor != null) { stale = true; return }
        stale = false
        request?.cancel()
        current = current.copy(loading = true, problem = null)
        request = scope.launch {
            try {
                val views = client.views()
                ensureActive()
                current = current.copy(loading = false, configured = views.associateBy { it.fragment })
            } catch (e: ChatFailure) {
                ensureActive()
                current = current.copy(loading = false, problem = e.problem)
            }
        }
    }

    fun open() { current = current.copy(open = true) }

    fun edit(fragment: String) {
        if (current.configured == null || current.loading || current.editor != null) return
        val original = current.configured?.get(fragment)
        val initial = original ?: NavigationView(fragment, true).let { if (it.builtIn == null) it.copy(name = "") else it }
        current = current.copy(open = true, editor = ViewEditor(original, initial), problem = null)
    }

    fun update(input: NavigationView) {
        val editor = current.editor ?: return
        if (current.saving || input.fragment != editor.input.fragment) return
        current = current.copy(editor = editor.copy(input = input), problem = null)
    }

    fun confirmRemoval() {
        val editor = current.editor ?: return
        if (!current.saving && editor.original != null) current = current.copy(editor = editor.copy(deleting = true), problem = null)
    }

    fun back() {
        if (current.saving) return
        val editor = current.editor
        if (editor?.deleting == true) current = current.copy(editor = editor.copy(deleting = false), problem = null)
        else if (editor == null) current = current.copy(open = false)
        else {
            current = current.copy(editor = null, problem = null)
            if (stale) refresh()
        }
    }

    fun save() {
        val edit = current.editor ?: return
        if (!current.valid) return
        current = current.copy(saving = true, problem = null)
        request = scope.launch {
            try {
                if (edit.deleting) client.removeView(edit.input.fragment) else client.saveView(edit.original, edit.normalized)
                ensureActive()
                val configured = current.configured.orEmpty() - edit.input.fragment
                current = current.copy(saving = false, editor = null,
                    configured = if (edit.deleting) configured else configured + (edit.input.fragment to edit.normalized))
                refresh()
            } catch (e: ChatFailure) {
                ensureActive()
                current = current.copy(saving = false, problem = e.problem)
            }
        }
    }
}
