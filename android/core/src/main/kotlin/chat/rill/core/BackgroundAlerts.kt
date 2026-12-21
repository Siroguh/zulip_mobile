package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** No message text, names or URLs are needed to open an authenticated message. */
data class AlertTarget(val message: Long, val participants: Set<Long>?, val channel: Boolean = false) {
    fun link() = ConversationLink.Anchored(message, true, participants?.let { ConversationLink.Direct(it) })
}

data class AlertCursor(val through: Long, val target: AlertTarget? = null) {
    /** A previous notification can survive a refresh, but never turn into a new alert. */
    fun advance(latest: Long, eligible: List<AlertTarget>): AlertCursor {
        val next = eligible.filter { it.message > through }.maxByOrNull { it.message }
        return AlertCursor(maxOf(through, latest, next?.message ?: 0), next ?: target?.takeIf { it in eligible })
    }
}

data class AlertScope(val channels: Boolean = false, val words: Boolean = false) {
    val includesChannels get() = channels || words
}

data class PauseState(val paused: Boolean? = null, val busy: Boolean = false, val problem: Problem? = null) {
    val canCheck get() = paused == false && !busy
}

/** One local switch for all organizations. Keep each account's subscription choices intact. */
class AlertPause(private val scope: CoroutineScope, private val load: suspend () -> Boolean,
                 private val save: suspend (Boolean) -> Unit) {
    private val mutable = MutableStateFlow(PauseState())
    val state = mutable.asStateFlow()

    init { retry() }

    fun retry() = update(null)
    fun set(paused: Boolean) = update(paused)

    private fun update(paused: Boolean?) {
        val before = mutable.value
        if (before.busy || paused != null && (before.paused == null || paused == before.paused)) return
        mutable.value = PauseState(paused ?: before.paused, busy = true)
        scope.launch {
            mutable.value = try {
                if (paused != null) save(paused)
                PauseState(paused ?: load())
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { before.copy(problem = Problem.Storage) }
        }
    }
}

sealed interface AlertAction {
    data object Load : AlertAction
    data class Configure(val scope: AlertScope) : AlertAction
    data object Check : AlertAction
    data object Disable : AlertAction
    sealed interface Instant : AlertAction {
        fun matches(current: InstantAlerts?) = when (this) {
            Register -> current == null
            is CheckRegistration -> current?.device == device && current.status != InstantStatus.Removing
            is Unregister -> current?.device == device
        }
    }
    data object Register : Instant
    data class CheckRegistration(val device: Long) : Instant
    data class Unregister(val device: Long) : Instant
}
enum class InstantStatus { Pending, Active, Unconfirmed, Removing, UpdateApp }
data class InstantAlerts(val device: Long, val status: InstantStatus, val lastTest: Long? = null)
data class AlertSettings(val checked: Long? = null, val scope: AlertScope = AlertScope(), val busy: Boolean = false,
                         val problem: Problem? = null, val instant: InstantAlerts? = null, val registrationRemoved: Boolean = false)

class BackgroundAlerts(private val scope: CoroutineScope, private val perform: suspend (AlertAction) -> AlertSettings) {
    private val mutable = MutableStateFlow(AlertSettings())
    val state = mutable.asStateFlow()

    fun run(action: AlertAction) {
        val before = mutable.value
        if (before.busy || action is AlertAction.Configure && before.checked != null && action.scope == before.scope ||
            action is AlertAction.Configure && before.instant?.status !in listOf(null, InstantStatus.Removing) ||
            action is AlertAction.Instant && (!action.matches(before.instant) || before.checked != null && action !is AlertAction.Unregister) ||
            action in listOf(AlertAction.Check, AlertAction.Disable) && before.checked == null) return
        mutable.value = before.copy(busy = true, problem = null, registrationRemoved = false)
        scope.launch {
            mutable.value = try { perform(action) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { before.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Storage) }
        }
    }
}
