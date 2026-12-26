package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class ExportConsent(val userId: Long, val consented: Boolean, val audience: Setting.EmailAudience?)

data class ConsentPanel(val rows: List<ExportConsent> = emptyList(), val names: Map<Long, String> = emptyMap(),
                        val loading: Boolean = false, val problem: Problem? = null)

/** A read-only admin snapshot. Discard the old list before any access or membership recheck. */
class ExportConsents internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<ConsentPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    internal fun open() {
        request?.cancel()
        mutable.value = ConsentPanel(loading = true)
        request = scope.launch {
            val panel = try {
                if (client.currentRole() !in setOf(UserRole.Owner, UserRole.Administrator)) throw ChatFailure(Problem.Forbidden)
                val names = client.people().associate { it.id to it.name }
                val rows = client.exportConsents().sortedWith(compareBy({ names[it.userId]?.lowercase() }, { it.userId }))
                ConsentPanel(rows, names)
            } catch (e: ChatFailure) { ConsentPanel(problem = e.problem) }
            ensureActive()
            mutable.value = panel
        }
    }

    fun refresh() { if (mutable.value != null) open() }

    internal fun apply(changes: Set<Change>) {
        if (mutable.value == null) return
        when {
            Change.Disconnected in changes || Change.AccessDenied in changes || Change.AccountChanged in changes -> close()
            Change.Registered in changes || Change.ExportConsents in changes || Change.People in changes -> open()
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
