package chat.zurill.core

import kotlinx.coroutines.*

const val MAX_UPLOAD_FILES = 20

/** Hold temporary access through review and manual retries, even between requests. */
internal class FileAccess(private val scope: CoroutineScope) {
    private var grant: CompletableJob? = null

    fun hold(release: () -> Unit) {
        check(grant == null)
        grant = Job(scope.coroutineContext[Job]).apply { invokeOnCompletion { release() } }
    }

    fun close() {
        grant?.complete()
        grant = null
    }
}

internal suspend fun readSelection(count: Int, document: suspend (Int) -> Upload) = withContext(Dispatchers.IO) {
    require(count in 1..MAX_UPLOAD_FILES)
    List(count) { index ->
        ensureActive()
        try { SharedFile(document(index)) }
        catch (_: Exception) { ensureActive(); throw ChatFailure(Problem.UploadAccess) }
    }
}

data class SharedFile internal constructor(val file: Upload, val result: Attachment? = null, val uncertain: Boolean = false,
                                           internal val checkpoint: UploadTransfer? = null) {
    val confirmed get() = checkpoint?.confirmed
    fun oversized(limitMiB: Int?) = result == null && limitMiB != null &&
        (limitMiB == 0 || (file.size ?: 0) > limitMiB * 1024L * 1024)
    override fun toString() = "SharedFile(uploaded=${result != null})"
}

internal fun List<SharedFile>.interrupted(uploading: Upload?, problem: Problem?) = map { row ->
    when {
        row.file !== uploading -> row
        problem == Problem.UploadLost -> row.copy(uncertain = true, checkpoint = null)
        problem == null || problem == Problem.Network || problem == Problem.Server -> row.copy(uncertain = true)
        else -> row
    }
}

/** One transfer per file. Keep completed links available for manual recovery,
 * but don't touch the composition until the entire selection is ready. */
internal suspend fun ComposerClient.uploadBatch(
    files: List<SharedFile>,
    limit: () -> Int?,
    checkDestination: () -> Unit,
    progress: (List<SharedFile>, Upload?) -> Unit,
): List<SharedFile> {
    require(files.size in 1..MAX_UPLOAD_FILES)
    val initialLimit = limit()
    if (files.any { it.oversized(initialLimit) }) throw ChatFailure(Problem.UploadSize)
    var completed = files
    for ((index, row) in files.withIndex()) {
        if (row.result != null) continue
        suspend fun check() {
            currentCoroutineContext().ensureActive()
            checkDestination()
            if (row.oversized(limit())) throw ChatFailure(Problem.UploadSize)
        }
        check()
        progress(completed, row.file)
        val transfer = row.checkpoint ?: resumable(row.file)
        val result = transfer?.transfer { next ->
            check()
            completed = completed.toMutableList().apply { set(index, row.copy(checkpoint = next, uncertain = false)) }
            progress(completed, row.file)
        } ?: upload(row.file)
        currentCoroutineContext().ensureActive()
        completed = completed.toMutableList().apply { set(index, row.copy(result = result, uncertain = false, checkpoint = null)) }
        progress(completed, null)
    }
    return completed
}

internal fun List<SharedFile>.links() = joinToString("\n") { requireNotNull(it.result).markdown() }
