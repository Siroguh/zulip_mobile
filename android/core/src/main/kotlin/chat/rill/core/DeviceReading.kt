package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface ReadPolicyStorage {
    suspend fun load(): Setting.Read
    suspend fun save(policy: Setting.Read)
}

data class DeviceReadState(val policy: Setting.Read?, val saving: Boolean = false, val problem: Problem? = null)

/** Device-wide, independent of every account's web preference. Never mark messages during restore. */
class DeviceReading(private val scope: CoroutineScope, private val storage: ReadPolicyStorage? = null) {
    private val mutable = MutableStateFlow(DeviceReadState(if (storage == null) Setting.Read.Always else null))
    val state = mutable.asStateFlow()

    init { if (storage != null) restore() }

    fun restore() {
        if (storage == null || mutable.value.policy != null || mutable.value.saving) return
        update { storage.load() }
    }

    fun set(policy: Setting.Read) {
        val current = mutable.value
        if (current.saving || current.policy == null || current.policy == policy) return
        update { storage?.save(policy); policy }
    }

    private fun update(operation: suspend () -> Setting.Read) {
        val before = mutable.value
        mutable.value = before.copy(saving = true, problem = null)
        scope.launch {
            try {
                val value = operation()
                ensureActive()
                mutable.value = DeviceReadState(value)
            } catch (_: Exception) {
                ensureActive()
                mutable.value = before.copy(problem = Problem.Storage)
            }
        }
    }
}
