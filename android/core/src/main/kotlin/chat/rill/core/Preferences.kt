package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class Preference { ChannelFolders, InboxFolders }

sealed interface Setting {
    data class Toggle(val enabled: Boolean) : Setting
}

data class PreferenceState(
    val values: Map<Preference, Setting> = emptyMap(),
    val saving: Preference? = null,
    val failed: Preference? = null,
    val problem: Problem? = null,
) {
    fun enabled(key: Preference) = (values[key] as? Setting.Toggle)?.enabled
}

/** Use only settings actually returned by the organization. Live events supersede pending writes. */
class Preferences(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(PreferenceState())
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var received = false

    internal fun apply(change: Change.Preferences, replace: Boolean) {
        if (replace || current.saving in change.values) received = true
        current = current.copy(values = if (replace) change.values else current.values + change.values)
    }

    fun set(key: Preference, value: Setting) {
        val before = current.values[key] ?: return
        if (current.saving != null || before == value || before::class != value::class) return
        received = false
        current = current.copy(saving = key, failed = null, problem = null)
        scope.launch {
            try {
                client.setPreference(key, value)
                ensureActive()
                if (!received) current = current.copy(values = current.values + (key to value))
            } catch (e: ChatFailure) {
                ensureActive()
                current = current.copy(failed = key, problem = e.problem)
            } finally {
                current = current.copy(saving = null)
            }
        }
    }
}
