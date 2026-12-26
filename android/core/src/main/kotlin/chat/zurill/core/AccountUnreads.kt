package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

data class UnreadTotal(val count: Int, val incomplete: Boolean = false)

data class AccountCount(val total: UnreadTotal? = null, val loading: Boolean = false, val failed: Boolean = false)

/** Foreground snapshots for the other accounts. The selected account already has
 * a live inbox. No credentials, names, message IDs or background queues are kept. */
class AccountUnreads(private val scope: CoroutineScope, private val now: () -> Long,
                     private val read: suspend (WorkspaceId) -> UnreadTotal) {
    private val mutable = MutableStateFlow<Map<WorkspaceId, AccountCount>>(emptyMap())
    val state = mutable.asStateFlow()
    private val checked = mutableMapOf<WorkspaceId, Long>()
    private val pending = mutableMapOf<WorkspaceId, Job>()
    private val limit = Semaphore(2)
    private var timer: Job? = null

    fun resume(others: Set<WorkspaceId>) {
        pause()
        checked.keys.retainAll(others)
        mutable.value = others.associateWith { mutable.value[it] ?: AccountCount() }
        if (others.isEmpty()) return
        timer = scope.launch(start = CoroutineStart.LAZY) {
            while (isActive) {
                refresh()
                delay(120_000)
            }
        }
        timer?.start()
    }

    fun pause() {
        timer?.cancel()
        timer = null
        pending.values.toList().forEach { it.cancel() }
        pending.clear()
        mutable.value = mutable.value.mapValues { (_, value) -> value.copy(loading = false) }
    }

    /** A notification write can race a foreground snapshot or finish while paused. */
    fun invalidate(id: WorkspaceId) {
        checked.remove(id)
        pending.remove(id)?.cancel()
        if (id in mutable.value) refresh()
    }

    fun refresh(force: Boolean = false) {
        if (timer == null) return
        for ((id, previous) in mutable.value) {
            if (id in pending || !force && checked[id]?.let { now() - it < 15_000 } == true) continue
            mutable.value += id to previous.copy(loading = true)
            val task = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val result = try {
                        AccountCount(limit.withPermit { read(id) })
                    } catch (e: CancellationException) { throw e }
                    catch (e: Exception) {
                        val keep = (e as? ChatFailure)?.problem == Problem.Network
                        AccountCount(previous.total.takeIf { keep }, failed = true)
                    }
                    ensureActive()
                    checked[id] = now()
                    mutable.value += id to result
                } finally {
                    pending.remove(id, coroutineContext.job)
                }
            }
            pending[id] = task
            task.start()
        }
    }
}
