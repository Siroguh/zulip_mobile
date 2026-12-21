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
    data object Register : AlertAction
    data object Unregister : AlertAction
}
enum class InstantStatus { Pending, Active, Unconfirmed, Removing, UpdateApp }
data class InstantAlerts(val device: Long, val status: InstantStatus)
data class AlertSettings(val checked: Long? = null, val scope: AlertScope = AlertScope(), val busy: Boolean = false,
                         val problem: Problem? = null, val instant: InstantAlerts? = null)

class BackgroundAlerts(private val scope: CoroutineScope, private val perform: suspend (AlertAction) -> AlertSettings) {
    private val mutable = MutableStateFlow(AlertSettings())
    val state = mutable.asStateFlow()

    fun run(action: AlertAction) {
        val before = mutable.value
        if (before.busy || action is AlertAction.Configure && before.checked != null && action.scope == before.scope ||
            action is AlertAction.Configure && before.instant?.status !in listOf(null, InstantStatus.Removing) ||
            action == AlertAction.Register && (before.checked != null || before.instant?.status == InstantStatus.Removing) ||
            action == AlertAction.Unregister && before.instant == null ||
            action in listOf(AlertAction.Check, AlertAction.Disable) && before.checked == null) return
        mutable.value = before.copy(busy = true, problem = null)
        scope.launch {
            mutable.value = try { perform(action) }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { before.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Storage) }
        }
    }
}
