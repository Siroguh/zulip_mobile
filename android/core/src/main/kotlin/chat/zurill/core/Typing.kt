package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

enum class Privacy { DirectTyping, ChannelTyping, ReceiveTyping, ReadReceipts, Presence }

data class TypingTiming(val repeatMs: Long = 10_000, val stopMs: Long = 5_000, val expiryMs: Long = 15_000,
                        val supportsEdits: Boolean = false)
data class Typist(val key: String, val sender: Long, val editing: Long? = null)
data class TypingTarget(val chat: Conversation, val editing: Long? = null)
data class PrivacyState(val settings: Map<Privacy, Boolean> = emptyMap(), val saving: Privacy? = null,
                        val problem: Problem? = null)

/** Indicators belong to the current foreground queue, not the navigation history. */
class Typing(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(emptySet<Typist>())
    val active = mutable.asStateFlow()
    private val preferences = MutableStateFlow(PrivacyState())
    val privacy = preferences.asStateFlow()
    private val timers = mutableMapOf<Typist, Job>()
    private var timing: TypingTiming? = null
    private var outgoing: TypingTarget? = null
    private var repeat: Job? = null
    private var idle: Job? = null
    private val serial = Mutex()

    internal fun reset() {
        stop()
        timing = null
        clearIndicators()
    }

    private fun clearIndicators() {
        timers.values.forEach { it.cancel() }
        timers.clear()
        mutable.value = emptySet()
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Disconnected in changes || Change.Registered in changes) reset()
        changes.filterIsInstance<Change.PrivacySettings>().forEach { update ->
            if (update.timing != null) {
                timing = update.timing
                preferences.value = preferences.value.copy(settings = update.settings)
            } else updateSettings(update.settings)
        }
        val config = timing ?: return
        if (preferences.value.settings[Privacy.ReceiveTyping] == false) return
        for (batch in changes.filterIsInstance<Change.Typing>()) for ((who, started) in batch.updates) {
            if (who.sender == client.me.id) continue
            timers.remove(who)?.cancel()
            if (started) timers[who] = scope.launch {
                delay(config.expiryMs)
                timers.remove(who)
                mutable.value = mutable.value - who
            }
        }
        mutable.value = timers.keys.toSet()
    }

    fun setPrivacy(setting: Privacy, value: Boolean) {
        val state = preferences.value
        if (state.saving != null || setting !in state.settings || state.settings[setting] == value) return
        preferences.value = state.copy(saving = setting, problem = null)
        scope.launch {
            try {
                client.setPrivacy(setting, value)
                ensureActive()
                updateSettings(mapOf(setting to value))
            } catch (e: ChatFailure) {
                preferences.value = preferences.value.copy(problem = e.problem)
            } finally {
                preferences.value = preferences.value.copy(saving = null)
            }
        }
    }

    private fun updateSettings(changes: Map<Privacy, Boolean>) {
        preferences.value = preferences.value.copy(settings = preferences.value.settings + changes)
        if (changes[Privacy.ReceiveTyping] == false) clearIndicators()
        outgoing?.let { if (!allowed(it)) stop() }
    }

    private fun allowed(target: TypingTarget): Boolean {
        val config = timing ?: return false
        if (target.editing != null && !config.supportsEdits) return false
        val key = if (target.chat is Conversation.Direct) Privacy.DirectTyping else Privacy.ChannelTyping
        return preferences.value.settings[key] == true
    }

    internal fun activity(target: TypingTarget) {
        val config = timing ?: return
        if (!allowed(target)) return
        if (outgoing != target) {
            stop()
            outgoing = target
            repeat = scope.launch {
                while (isActive) {
                    notify(target, true)
                    delay(config.repeatMs)
                }
            }
        }
        idle?.cancel()
        idle = scope.launch { delay(config.stopMs); stop() }
    }

    internal fun stop() {
        val target = outgoing ?: return
        outgoing = null
        idle?.cancel()
        repeat?.cancel()
        scope.launch { notify(target, false) }
    }

    private suspend fun notify(target: TypingTarget, start: Boolean) = serial.withLock {
        try {
            withTimeoutOrNull(3_000) { client.typing(target, start) }
        } catch (_: ChatFailure) {
            // An indicator expires on its own; it must never block sending a message.
        }
    }
}
