package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ChannelFolder(val id: Long, val name: String, val description: String = "", val archived: Boolean = false,
                         val rendered: String = "")
data class FolderLimits(val name: Int, val description: Int, val reorder: Boolean)

interface FolderClient {
    suspend fun folders(): List<ChannelFolder>
    suspend fun folderAdmin(): Boolean
    suspend fun createFolder(name: String, description: String): Long
    suspend fun updateFolder(before: ChannelFolder, after: ChannelFolder)
    suspend fun orderFolders(ids: List<Long>)
}

data class FolderEdit(val original: ChannelFolder?, val input: ChannelFolder) {
    val normalized get() = input.copy(name = input.name.trim())
    val archiveChange get() = original != null && original.archived != input.archived
}

data class FolderState(
    val limits: FolderLimits? = null, val items: List<ChannelFolder> = emptyList(),
    val open: Boolean = false, val admin: Boolean = false, val edit: FolderEdit? = null,
    val order: List<Long>? = null, val loading: Boolean = false, val saving: Boolean = false, val problem: Problem? = null,
) {
    val active get() = items.filterNot { it.archived }
    val duplicate get() = edit != null && items.any { it.id != edit.input.id && it.name.equals(edit.normalized.name, true) }
    val valid get(): Boolean {
        if (limits == null || !admin || saving || loading) return false
        if (order != null) return limits.reorder && order != items.map { it.id }
        val input = edit?.normalized ?: return false
        return edit.archiveChange || (input != edit.original && input.name.isNotEmpty() && !duplicate &&
            input.name.codePointCount(0, input.name.length) <= limits.name &&
            input.description.codePointCount(0, input.description.length) <= limits.description)
    }
}

class ChannelFolders(private val client: FolderClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(FolderState())
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var job: Job? = null
    private var stale = false

    internal fun apply(change: Change.Folders) {
        change.limits?.let { current = current.copy(limits = it) }
        if (current.edit != null || current.order != null) { stale = true; return }
        if (change.snapshot != null && !current.open) {
            job?.cancel()
            current = current.copy(items = change.snapshot, loading = false, problem = null)
        } else refresh()
    }

    fun open() {
        if (current.limits == null || current.open) return
        current = current.copy(open = true, admin = false)
        refresh()
    }

    fun refresh() {
        if (current.edit != null || current.order != null) { stale = true; return }
        stale = false
        job?.cancel()
        current = current.copy(loading = true, problem = null)
        job = scope.launch {
            try {
                val items = client.folders()
                val admin = current.open && client.folderAdmin()
                ensureActive()
                current = current.copy(items = items, admin = admin, loading = false)
            } catch (e: ChatFailure) {
                ensureActive()
                current = current.copy(problem = e.problem, admin = false, loading = false)
            }
        }
    }

    fun back() {
        if (current.saving) return
        val editing = current.edit != null || current.order != null
        current = current.copy(open = editing, edit = null, order = null, problem = null)
        if (stale) refresh()
    }

    private fun canBegin() = current.open && current.admin && !current.loading && !current.saving && current.edit == null && current.order == null

    fun begin(folder: ChannelFolder? = null, archive: Boolean = false) {
        if (!canBegin() || (folder != null && folder !in current.items)) return
        val input = folder ?: ChannelFolder(0, "")
        current = current.copy(edit = FolderEdit(folder, if (archive) input.copy(archived = !input.archived) else input))
    }

    fun update(input: ChannelFolder) {
        val edit = current.edit ?: return
        if (!current.saving && edit.input.id == input.id) current = current.copy(edit = edit.copy(input = input), problem = null)
    }

    fun reorder() {
        if (canBegin() && current.limits?.reorder == true) current = current.copy(order = current.items.map { it.id })
    }

    fun move(id: Long, offset: Int) {
        val order = current.order?.toMutableList() ?: return
        val index = order.indexOf(id)
        if (current.saving || index < 0 || index + offset !in order.indices) return
        order.add(index + offset, order.removeAt(index))
        current = current.copy(order = order, problem = null)
    }

    fun save() {
        if (!current.valid) return
        val order = current.order
        val edit = current.edit
        current = current.copy(saving = true, problem = null)
        job = scope.launch {
            try {
                if (order != null) client.orderFolders(order)
                else if (edit != null) {
                    val next = edit.normalized
                    if (edit.original == null) client.createFolder(next.name, next.description)
                    else client.updateFolder(edit.original, next)
                }
                ensureActive()
                current = current.copy(saving = false, edit = null, order = null)
                refresh()
            } catch (e: ChatFailure) {
                ensureActive()
                current = current.copy(saving = false, problem = e.problem)
            }
        }
    }
}
