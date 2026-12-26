package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

data class UploadSnapshot(val files: List<OwnedFile>, val organizationBytes: Long? = null)

enum class UploadOrder { Date, Name, Size, Message }

/** Small enough to keep with a navigation entry. Refresh the actual files on return. */
data class UploadView(
    val query: String = "",
    val unused: Boolean = false,
    val order: UploadOrder = UploadOrder.Date,
    val descending: Boolean = true,
    val selected: Long? = null,
) {
    fun rows(files: List<OwnedFile>): List<OwnedFile> {
        val text = query.trim()
        val id = text.removePrefix("#").toLongOrNull()
        val by = when (order) {
            UploadOrder.Date -> compareBy<OwnedFile> { it.created }
            UploadOrder.Name -> compareBy<OwnedFile, String>(String.CASE_INSENSITIVE_ORDER) { it.attachment.name }
            UploadOrder.Size -> compareBy<OwnedFile> { it.size }
            UploadOrder.Message -> compareBy<OwnedFile> { it.uses.maxOrNull() }
        }.thenBy { it.id }
        return files.filter { file ->
            (!unused || file.uses.isEmpty()) && (file.attachment.name.contains(text, true) || id != null && id in file.uses)
        }.sortedWith(if (descending) by.reversed() else by)
    }
}

enum class UploadNotice { Changed, Deleted, Unconfirmed }

data class UploadPanel(
    val view: UploadView,
    val snapshot: UploadSnapshot? = null,
    val busy: Boolean = false,
    val problem: Problem? = null,
    val notice: UploadNotice? = null,
) {
    val selected get() = snapshot?.files?.singleOrNull { it.id == view.selected }
}

class MyUploads internal constructor(
    private val client: ChatClient,
    private val scope: CoroutineScope,
    private val cache: WorkspaceCache,
    private val navigate: (Conversation, Long, UploadView) -> Unit,
) {
    private val mutable = MutableStateFlow<UploadPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    fun open(view: UploadView = UploadView()) {
        close()
        // Returning from a linked message always rechecks the selected file and its uses.
        val snapshot = if (view.selected == null) cache.uploads else null
        mutable.value = UploadPanel(view, snapshot)
        if (snapshot == null) refresh()
    }

    fun close() {
        request?.cancel()
        stale = false
        mutable.value = null
    }

    fun change(view: UploadView) {
        val panel = mutable.value ?: return
        if (panel.busy || panel.snapshot == null) return
        if (view.selected != null && panel.snapshot.files.none { it.id == view.selected }) return
        mutable.value = panel.copy(view = view, notice = null, problem = null)
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.busy || panel.selected == null) close() else change(panel.view.copy(selected = null))
    }

    private fun UploadPanel.updated(snapshot: UploadSnapshot, notice: UploadNotice? = null): UploadPanel {
        val missing = view.selected != null && snapshot.files.none { it.id == view.selected }
        return UploadPanel(if (missing) view.copy(selected = null) else view, snapshot,
            notice = notice ?: if (missing) UploadNotice.Changed else null)
    }

    internal fun invalidate() {
        cache.uploads = null
        val panel = mutable.value ?: return
        if (panel.busy) stale = true else reload(panel.notice)
    }

    fun refresh() = reload(null)

    private fun reload(notice: UploadNotice?) = run { panel ->
        cache.uploads = null
        val queue = cache.queue
        val snapshot = client.files()
        currentCoroutineContext().ensureActive()
        val files = snapshot.files
        if (!stale && queue != null && queue === cache.queue && files.size <= 2_000 &&
            files.sumOf { it.uses.size.toLong() } <= 20_000 &&
            files.sumOf { it.attachment.name.length.toLong() + it.attachment.url.length } <= 500_000)
            cache.uploads = snapshot
        panel.updated(snapshot, notice)
    }

    fun message(id: Long) = run { panel ->
        if (panel.selected?.uses?.contains(id) != true) return@run panel
        val chat = client.messageConversation(id)
        currentCoroutineContext().ensureActive()
        navigate(chat, id, panel.view)
        null
    }

    fun remove(reviewed: OwnedFile) = run { panel ->
        if (reviewed != panel.selected) return@run panel
        cache.uploads = null
        val latest = client.files()
        currentCoroutineContext().ensureActive()
        if (latest.files.singleOrNull { it.id == reviewed.id } != reviewed)
            return@run panel.updated(latest, UploadNotice.Changed)
        try {
            client.removeFile(reviewed.id)
        } catch (failure: Exception) {
            currentCoroutineContext().ensureActive()
            // A lost response can mean the link is already gone. Never replay a DELETE.
            val after = try { client.files() } catch (_: Exception) {
                return@run UploadPanel(panel.view.copy(selected = null), notice = UploadNotice.Unconfirmed)
            }
            if (after.files.none { it.id == reviewed.id }) return@run panel.updated(after, UploadNotice.Deleted)
            return@run panel.updated(after).copy(problem = failure.problem())
        }
        panel.updated(UploadSnapshot(latest.files.filterNot { it.id == reviewed.id }), UploadNotice.Deleted)
    }

    private fun Exception.problem() = (this as? ChatFailure)?.problem ?: Problem.Server

    private fun run(work: suspend (UploadPanel) -> UploadPanel?) {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val start = panel.copy(problem = null, notice = null)
        mutable.value = start.copy(busy = true)
        request = scope.launch {
            val result = try { work(start) } catch (e: Exception) { start.copy(problem = e.problem()) }
            ensureActive()
            mutable.value = result
            if (stale && result != null) {
                stale = false
                reload(result.notice)
            }
        }
    }
}
