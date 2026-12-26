package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Bound to a single verified account. Newest composition first. */
class DraftStorage(val initial: List<LocalDraft>, val save: suspend (List<LocalDraft>) -> Unit)

/** Serialize writes, coalescing any edits made during an in-flight write. Only immutable
 * snapshots cross the dispatcher boundary. Keep unsaved changes retryable after I/O errors. */
internal class DraftWriter(private val scope: CoroutineScope, private val save: (suspend (List<LocalDraft>) -> Unit)?) {
    private var next: List<LocalDraft>? = null
    private var job: Job? = null
    private val failed = MutableStateFlow(false)
    val failure = failed.asStateFlow()

    fun submit(snapshot: List<LocalDraft>) {
        if (save == null) return
        next = snapshot
        retry()
    }

    fun retry() {
        if (save == null || next == null || job?.isActive == true) return
        job = scope.launch {
            while (true) {
                val snapshot = next ?: break
                next = null
                try {
                    save(snapshot)
                    failed.value = false
                } catch (_: Exception) {
                    ensureActive()
                    failed.value = true
                    if (next == null) {
                        next = snapshot
                        break
                    }
                }
            }
        }
    }

    suspend fun flush() {
        job?.join()
    }
}
