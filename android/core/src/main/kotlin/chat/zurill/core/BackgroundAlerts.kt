package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.security.MessageDigest
import java.util.Base64

/** No message text, names or URLs are needed to open an authenticated message. */
data class AlertTarget(val message: Long, val participants: Set<Long>?, val channel: Boolean = false,
                       val topic: String? = null) {
    init {
        require(message > 0 && (participants == null || !channel && topic == null && participants.isNotEmpty() && participants.all { it > 0 }))
    }

    // Older records lack a topic. Never group two unknown destinations together.
    val conversation get() = participants?.sorted()?.joinToString(",", "dm:") ?: topic ?: "message:$message"
    fun link() = ConversationLink.Anchored(message, true, participants?.let { ConversationLink.Direct(it) })

    companion object {
        // Use the same identity as Conversation.Thread without saving topic text.
        fun topic(channelId: Long, name: String): String = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(topicKey(channelId, name).toByteArray()))
    }
}

data class AlertCursor(val through: Long, val targets: List<AlertTarget> = emptyList(),
                       val previews: Map<AlertTarget, AlertPreview> = emptyMap()) {
    constructor(through: Long, target: AlertTarget?) : this(through, listOfNotNull(target))

    val target get() = targets.lastOrNull()

    /** Recheck every outstanding message. A previous notification can survive a refresh,
     * but a read, dismissed or relocated message must never turn into a new alert. */
    fun advance(latest: Long, eligible: List<AlertTarget>): AlertCursor {
        val previous = targets.associateBy { it.message }
        val next = eligible.filter { candidate ->
            val old = previous[candidate.message]
            candidate.message > through || old == candidate || old != null && old.topic == null && old == candidate.copy(topic = null)
        }.sortedBy { it.message }
        return AlertCursor(maxOf(through, latest, next.lastOrNull()?.message ?: 0), next)
    }
}

/** Only positive confirmations invalidate alerts. This also covers mixed batches
 * where an edit or deletion forces the rest of the history to reload. */
data class AlertRemoval(val ids: Set<Long> = emptySet(), val all: Boolean = false, val topic: String? = null,
                        val afterAll: Set<Long> = emptySet(), val through: AlertTarget? = null) {
    fun matches(target: AlertTarget) = target.message in ids || all && target.message !in afterAll || topic != null && target.topic == topic ||
        through != null && target.message <= through.message && target.conversation == through.conversation
}

internal fun Set<Change>.alertRemoval(readFlags: List<MessageUpdate.Flags>, updates: List<MessageUpdate>?,
                                      unreads: Change.Unreads?): AlertRemoval? {
    val cleared = mutableSetOf<Long>()
    for (event in readFlags) if (event.enabled) cleared.addAll(event.ids)
    for (change in this) if (change is Change.MessageLinks) {
        for (update in change.updates) if (update.deleted) cleared.addAll(update.ids)
    }
    val allRead = readFlags.lastOrNull { it.enabled && it.all }
        ?: return if (cleared.isEmpty()) null else AlertRemoval(cleared)
    // A push for a later arrival can beat this batch to the phone. Mixed batches
    // still have the queue's unread index after applying all events.
    val later = mutableSetOf<Long>()
    if (updates != null) {
        for (item in updates.asReversed()) {
            if (item === allRead) break
            if (item is MessageUpdate.New && item.message.unread) later += item.message.id
        }
    } else for (row in unreads?.rows.orEmpty()) {
        row.revision?.collectInto(later) ?: later.add(row.first)
    }
    return AlertRemoval(cleared, all = true, afterAll = later)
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
    data class Details(val details: AlertDetails) : AlertAction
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
                         val problem: Problem? = null, val instant: InstantAlerts? = null, val registrationRemoved: Boolean = false,
                         val details: AlertDetails = AlertDetails())

class BackgroundAlerts(private val scope: CoroutineScope, private val perform: suspend (AlertAction) -> AlertSettings) {
    private val mutable = MutableStateFlow(AlertSettings())
    val state = mutable.asStateFlow()

    fun run(action: AlertAction) {
        val before = mutable.value
        if (before.busy || action is AlertAction.Details && action.details == before.details ||
            action is AlertAction.Configure && before.checked != null && action.scope == before.scope ||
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
