package chat.rill.core

import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Only this opaque reference and the visible file's identity go into the encrypted message record. */
data class OfflineBlob(val id: UUID, val size: Int) {
    init { require(size in 0..maxBytes) }
    companion object {
        const val maxBytes = 4 * 1024 * 1024
        const val maxFiles = 8
        const val maxTotal = 16 * 1024 * 1024
    }
}

data class OfflineAttachment(val name: String, val fingerprint: String, val saved: OfflineBlob? = null,
                             internal val path: String? = null)

internal fun Message.offlineAttachments(organization: String): List<OfflineAttachment> {
    if (widget != null || match != null || !html.contains("/user_uploads/")) return emptyList()
    return body.visibleLinks().asSequence().mapNotNull { uploadLink(it, organization) }
        .filter { it.url.length <= 2048 && it.name.length <= 255 }.distinctBy { it.url }.take(16).map { file ->
            val digest = MessageDigest.getInstance("SHA-256").digest(file.url.toByteArray()).toHexString()
            OfflineAttachment(file.name, digest, path = file.url)
        }.toList()
}

val OfflineCopy.savedFiles get() = buildList { for (row in rows) row.files.mapNotNullTo(this) { it.saved } }

/** Reuse only a selection still attached to the same visible message, conversation and upload. */
internal class FileSelection(copy: OfflineCopy) {
    private val savedAt = copy.savedAt
    private val files = buildMap {
        for (row in copy.rows) for (file in row.files) file.saved?.let { put(Triple(row.id, row.key, file.fingerprint), it) }
    }

    fun restore(fresh: OfflineCopy): OfflineCopy {
        if (files.isEmpty() || fresh.savedAt - savedAt !in 0 until OfflineCopy.lifetime) return fresh
        return fresh.copy(rows = fresh.rows.map { row ->
            if (row.files.isEmpty()) row else row.copy(files = row.files.map {
                it.copy(saved = files[Triple(row.id, row.key, it.fingerprint)])
            })
        })
    }
}

interface OfflineFiles {
    suspend fun put(blob: OfflineBlob, bytes: ByteArray)
    suspend fun read(blob: OfflineBlob): ByteArray
    suspend fun retain(ids: Set<UUID>)
}

/** The demo has no account slot and never writes a file to disk. */
internal class MemoryFiles : OfflineFiles {
    private val data = mutableMapOf<UUID, ByteArray>()
    override suspend fun put(blob: OfflineBlob, bytes: ByteArray) { data[blob.id] = bytes }
    override suspend fun read(blob: OfflineBlob) = requireNotNull(data[blob.id]).copyOf()
    override suspend fun retain(ids: Set<UUID>) { data.keys.retainAll(ids) }
}

data class FileTransfer(val message: Long, val fingerprint: String, val problem: Problem? = null, val tooLarge: Boolean = false) {
    val busy get() = problem == null && !tooLarge
}

/** A download never locks Recent. Merge into the latest copy after any reads or arrivals. */
class OfflineTransfers internal constructor(private val client: DownloadClient, private val scope: CoroutineScope,
    private val current: StateFlow<OfflineState>, private val now: () -> Long, private val connected: () -> Boolean,
    private val commit: suspend (OfflineCopy, Pair<OfflineBlob, ByteArray>?) -> Unit) {
    private val mutable = MutableStateFlow<FileTransfer?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var writing = false

    internal fun reset(disconnected: Boolean = false) {
        if (disconnected && writing) return
        request?.cancel()
        request = null
        writing = false
        mutable.value = null
    }

    fun change(copy: OfflineCopy, row: OfflineRow, file: OfflineAttachment) {
        if (current.value.copy !== copy || current.value.busy || current.value.problem != null || !copy.available(now()) ||
            !connected() || mutable.value?.busy == true || copy.rows.none { it === row } || file !in row.files) return
        val path = file.path ?: return
        val saving = file.saved == null
        val remaining = OfflineBlob.maxTotal - copy.savedFiles.sumOf { it.size }
        if (saving && (copy.savedFiles.size >= OfflineBlob.maxFiles || remaining <= 0)) return
        val transfer = FileTransfer(row.id, file.fingerprint)
        mutable.value = transfer
        request = scope.launch {
            try {
                val payload = if (saving) {
                    val buffer = PreviewBuffer(minOf(remaining, OfflineBlob.maxBytes))
                    client.download(path, buffer) { _, _ -> }
                    ensureActive()
                    withContext(Dispatchers.Default) { OfflineBlob(UUID.randomUUID(), buffer.size()) to buffer.toByteArray() }
                } else null
                val latest = current.first { !it.busy }
                val base = latest.copy ?: return@launch
                if (!connected() || !base.available(now()) || latest.problem != null) return@launch
                val target = base.rows.find { it.id == row.id && it.key == row.key && file in it.files } ?: return@launch
                val next = target.copy(files = target.files.map { if (it == file) it.copy(saved = payload?.first) else it })
                writing = true
                commit(base.copy(rows = base.rows.map { if (it === target) next else it }), payload)
            } catch (e: Exception) {
                ensureActive()
                mutable.value = if (e is PreviewLimitExceeded) transfer.copy(tooLarge = true)
                    else transfer.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Storage)
            } finally {
                if (isActive) {
                    writing = false
                    if (mutable.value === transfer) mutable.value = null
                }
            }
        }
    }
}
