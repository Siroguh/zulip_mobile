package chat.zurill.core

import java.io.OutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class ExportType { Public, Consenting, All }
enum class ExportStatus { Pending, Ready, Failed, Deleted, PriorServer, Unavailable }

/** Signed download URLs stay in the transport, never in the workspace or review target. */
data class OrganizationExport(val id: Long, val creator: Long, val started: Long, val type: ExportType?,
                              val status: ExportStatus, val ended: Long? = null)

interface ExportClient {
    suspend fun exports(): List<OrganizationExport>
    suspend fun startExport(type: ExportType): Long?
    suspend fun deleteExport(id: Long)
    suspend fun downloadExport(target: OrganizationExport, output: OutputStream, progress: (Long, Long?) -> Unit)
}

fun OrganizationDefaults.exportChoices(role: UserRole): List<ExportType> = buildList {
    if (role != UserRole.Owner && role != UserRole.Administrator) return@buildList
    add(ExportType.Public)
    if (level >= 304) add(ExportType.Consenting)
    if (level >= 449 && role == UserRole.Owner && fullContentAccess) add(ExportType.All)
}

enum class ExportNotice { Changed, Unconfirmed, Requested, Deleted, Saved }
data class ExportTransfer(val target: OrganizationExport, val bytes: Long = 0, val total: Long? = null)
data class ExportsPanel(
    val rows: List<OrganizationExport> = emptyList(), val names: Map<Long, String> = emptyMap(),
    val choices: List<ExportType> = emptyList(), val loading: Boolean = false, val writing: Boolean = false,
    val picking: OrganizationExport? = null, val transfer: ExportTransfer? = null,
    val problem: Problem? = null, val notice: ExportNotice? = null,
) {
    val busy get() = loading || writing || transfer != null || picking != null
}

class OrganizationExports internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<ExportsPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    private suspend fun choices(): List<ExportType> {
        val defaults = client.organizationDefaults()
        return defaults.exportChoices(client.currentRole()).ifEmpty { throw ChatFailure(Problem.Forbidden) }
    }

    private suspend fun snapshot(): ExportsPanel {
        val options = choices()
        val rows = client.exports().sortedByDescending { it.id }
        val ids = rows.mapTo(mutableSetOf()) { it.creator }
        val names = if (ids.isEmpty()) emptyMap() else client.people().filter { it.id in ids }.associate { it.id to it.name }
        return ExportsPanel(rows, names, options)
    }

    internal fun open() {
        if (mutable.value?.busy == true) return
        mutable.value = ExportsPanel(loading = true)
        request = scope.launch { reconcile() }
    }

    fun refresh() { if (mutable.value != null) open() }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        when {
            Change.AccountChanged in changes || Change.AccessDenied in changes || Change.Disconnected in changes -> close()
            Change.Registered in changes || Change.Exports in changes || Change.People in changes || Change.ExportConsents in changes ->
                if (panel.busy) stale = true else open()
        }
    }

    private suspend fun reconcile(notice: ExportNotice? = null, failure: Problem? = null) {
        do {
            stale = false
            val result = try { snapshot().copy(notice = notice, problem = failure) }
            catch (e: ChatFailure) { ExportsPanel(problem = e.problem, notice = notice) }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    fun create(reviewed: ExportsPanel, type: ExportType) {
        if (type !in reviewed.choices) return
        change(reviewed) { client.startExport(type); ExportNotice.Requested }
    }

    fun delete(reviewed: ExportsPanel, target: OrganizationExport) {
        if (target !in reviewed.rows || target.status != ExportStatus.Ready) return
        change(reviewed) { client.deleteExport(target.id); ExportNotice.Deleted }
    }

    private fun change(reviewed: ExportsPanel, write: suspend () -> ExportNotice) {
        if (reviewed !== mutable.value || reviewed.busy) return
        mutable.value = reviewed.copy(writing = true, notice = null, problem = null)
        request = scope.launch {
            var attempted = false
            val notice = try {
                val latest = snapshot()
                ensureActive()
                if (stale || reviewed.choices != latest.choices || reviewed.rows != latest.rows) ExportNotice.Changed
                else { attempted = true; write() }
            } catch (e: ChatFailure) {
                ensureActive()
                reconcile(if (attempted) ExportNotice.Unconfirmed else null, e.problem)
                return@launch
            }
            ensureActive()
            reconcile(notice)
        }
    }

    fun choose(target: OrganizationExport): Boolean {
        val panel = mutable.value ?: return false
        if (panel.busy || target.status != ExportStatus.Ready || target !in panel.rows) return false
        mutable.value = panel.copy(picking = target)
        return true
    }

    fun save(openStream: (() -> OutputStream)?, discardPartial: () -> Unit = {}) {
        val panel = mutable.value ?: return
        val target = panel.picking ?: return
        if (openStream == null) {
            mutable.value = panel.copy(picking = null)
            if (stale) refresh()
            return
        }
        val transfer = ExportTransfer(target)
        val active = panel.copy(picking = null, transfer = transfer, problem = null, notice = null)
        mutable.value = active
        request = scope.launch {
            val failure = try {
                choices()
                withContext(Dispatchers.IO) {
                    val stream = openStream()
                    try {
                        stream.use { output ->
                            client.downloadExport(target, output) { bytes, total ->
                                ensureActive()
                                mutable.update { if (isActive && it?.transfer?.target == target)
                                    active.copy(transfer = transfer.copy(bytes = bytes, total = total)) else it }
                            }
                        }
                    } catch (e: Exception) {
                        runCatching(discardPartial)
                        throw e
                    }
                }
                null
            } catch (e: Exception) { (e as? ChatFailure)?.problem ?: Problem.Storage }
            ensureActive()
            reconcile(if (failure == null) ExportNotice.Saved else null, failure)
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
