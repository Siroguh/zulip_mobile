package chat.zurill.core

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

private fun Attachment.fingerprint() = MessageDigest.getInstance("SHA-256").digest(url.toByteArray()).toHexString()

// The name can appear in the system's export picker. Disallow path components
// and direction overrides that could disguise the extension.
fun safeOfflineName(name: String) = name.isNotBlank() && name.length <= 255 && name != "." && name != ".." &&
    name.none { it.isISOControl() || it == '/' || it == '\\' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' }

internal fun Message.offlineAttachments(organization: String): List<OfflineAttachment> {
    if (widget != null || match != null || !html.mayContainUpload()) return emptyList()
    // The presentation pass also recognizes standalone paths split across styled runs.
    // Only collect visible links; never use thumbnail metadata or walk into a spoiler.
    return body.liveBlocks(organization).visibleLinks {}.asSequence()
        .mapNotNull { uploadLink(it, organization) }.distinctBy { it.url }
        .filter { it.url.length <= 2048 && safeOfflineName(it.name) }.take(16).map { file ->
            OfflineAttachment(file.name, file.fingerprint(), path = file.url)
        }.toList()
}

val OfflineCopy.savedFiles get() = buildList { for (row in rows) row.files.mapNotNullTo(this) { it.saved } }

/** A reader only has the current manifest and its account-bound blob store. Reopened
 * records have no URL, so match the canonical original exactly, even across messages. */
class OfflineMedia(val copy: OfflineCopy, private val files: OfflineFiles, val organization: String,
                   private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {
    private val selected = copy.rows.flatMap { row -> row.files.filter { it.saved != null } }
    val saved = selected.mapNotNull { it.saved }

    fun available() = copy.available(now())

    // Keep the labels of named links. The shared presentation pass places each
    // distinct upload beside its link and applies the same image budget to spoilers.
    fun markdown(text: String) = MessageBody(localMarkdown(text, imagePreviews = false)).let {
        it.uploadReviewBlocks(organization) ?: it.blocks
    }

    fun image(original: String): OfflineAttachment? {
        if (!available()) return null
        val target = previewUpload(original, organization)?.takeUnless { it.isVideo } ?: return null
        val fingerprint = target.fingerprint()
        return selected.find { it.name == target.name && it.fingerprint == fingerprint }
    }

    suspend fun read(file: OfflineAttachment): ByteArray {
        require(available() && file in selected)
        val blob = requireNotNull(file.saved)
        return files.read(blob).also { require(it.size == blob.size && available()) }
    }
}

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
