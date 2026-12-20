package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Landing(val code: Int) {
    Unread(1), Conversations(2), Newest(3);

    fun position(screen: Screen): Position = when {
        this == Unread && screen is Screen.Timeline -> Position.FirstUnread
        this != Newest && screen is Screen.Thread -> Position.FirstUnread
        else -> Position.Latest
    }
}

data class ReadingOptions(val policy: Setting.Read = Setting.Read.Always, val landing: Landing = Landing.Newest,
                          val theme: Setting.Theme = Setting.Theme.System, val inAppBrowser: Boolean = false,
                          val autoplayImages: Boolean = false)

interface ReadPolicyStorage {
    suspend fun load(): ReadingOptions
    suspend fun save(options: ReadingOptions)
}

data class DeviceReadState(val options: ReadingOptions?, val saving: Boolean = false, val problem: Problem? = null) {
    val policy get() = options?.policy
}

/** Device-wide, independent of every account's web preference. Never mark messages during restore. */
class DeviceReading(private val scope: CoroutineScope, private val storage: ReadPolicyStorage? = null) {
    private val mutable = MutableStateFlow(DeviceReadState(if (storage == null) ReadingOptions() else null))
    val state = mutable.asStateFlow()

    init { if (storage != null) restore() }

    fun restore() {
        if (storage == null || mutable.value.policy != null || mutable.value.saving) return
        update { storage.load() }
    }

    suspend fun initialPosition(screen: Screen): Position = state.first { !it.saving || it.options != null }
        .options?.landing?.position(screen) ?: Position.Latest

    fun set(policy: Setting.Read) = save { copy(policy = policy) }
    fun landAt(landing: Landing) = save { copy(landing = landing) }
    fun theme(theme: Setting.Theme) = save { copy(theme = theme) }
    fun inAppBrowser(enabled: Boolean) = save { copy(inAppBrowser = enabled) }
    fun autoplayImages(enabled: Boolean) = save { copy(autoplayImages = enabled) }

    private fun save(change: ReadingOptions.() -> ReadingOptions) {
        val current = mutable.value
        val next = current.options?.change() ?: return
        if (current.saving || current.options == next) return
        // Never start sending read receipts until a change of policy is durable.
        update(next.takeIf { it.policy == current.policy }) { storage?.save(next); next }
    }

    private fun update(preview: ReadingOptions? = null, operation: suspend () -> ReadingOptions) {
        val before = mutable.value
        mutable.value = before.copy(options = preview ?: before.options, saving = true, problem = null)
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
