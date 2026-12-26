package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Null bounds are explicit server choices. An absent policy never enables the action. */
data class DeletionPolicy(val minimum: Int?, val maximum: Int?, val demoDeadline: Long? = null) {
    val valid get() = (minimum == null || minimum > 0) && (maximum == null || maximum >= (minimum ?: 0)) &&
        (demoDeadline == null || demoDeadline > 0)

    fun limits(now: Long, emailConfigured: Boolean): DeletionPolicy? {
        if (!valid) return null
        val deadline = demoDeadline ?: return this
        if (deadline <= now) return null
        val remaining = ((deadline - now) / 86400).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        return DeletionPolicy(null, if (emailConfigured) remaining else 0, deadline)
    }

    fun allows(days: Int?) = valid && when (days) {
        null -> maximum == null && demoDeadline == null
        0 -> minimum == null
        else -> days >= (minimum ?: 1) && (maximum == null || days <= maximum)
    }

    companion object { const val LEVEL = 332 }
}

enum class DeletionChoice { Keep, Later, Immediately }
enum class ClosureStage { Loading, Choose, Review, Submitting, Changed, Unconfirmed, Done }

data class ClosurePanel(
    val name: String, val host: String, val stage: ClosureStage = ClosureStage.Loading,
    val policy: DeletionPolicy? = null, val choice: DeletionChoice? = null, val input: String = "",
    val confirmation: String = "", val problem: Problem? = null,
) {
    val days get() = when (choice) {
        DeletionChoice.Immediately -> 0
        DeletionChoice.Later -> input.toIntOrNull()?.takeIf { it > 0 }
        else -> null
    }
    val valid get() = choice != null && (choice != DeletionChoice.Later || days != null) && policy?.allows(days) == true
    val confirmed get() = valid && stage == ClosureStage.Review && host.isNotBlank() && confirmation == host
    val locked get() = stage == ClosureStage.Submitting || stage == ClosureStage.Done
}

class OrganizationDeactivation internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
    private val now: () -> Long, private val reload: () -> Unit) {
    private val mutable = MutableStateFlow<ClosurePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var changed = false

    internal fun open(panel: OrganizationPanel) {
        val name = panel.profile?.name ?: return
        if (mutable.value != null || !panel.owner || panel.loading || panel.saving || panel.problem != null || panel.deletion == null) return
        val initial = ClosurePanel(name, client.webOrigin.removePrefix("https://"))
        mutable.value = initial
        changed = false
        request = scope.launch {
            try {
                val limits = verifiedPolicy(initial)
                ensureActive()
                mutable.value = if (limits != null && !changed) initial.copy(stage = ClosureStage.Choose, policy = limits)
                    else initial.copy(stage = ClosureStage.Changed)
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = initial.copy(stage = ClosureStage.Changed, problem = e.problem)
            }
        }
    }

    private suspend fun verifiedPolicy(panel: ClosurePanel): DeletionPolicy? {
        val defaults = client.organizationDefaults()
        if (defaults.level < DeletionPolicy.LEVEL || defaults.profile?.name != panel.name || defaults.deletion == null) return null
        val actor = client.myAccount()
        if (actor.person.id != client.me.id || !actor.active || actor.role != UserRole.Owner ||
            client.webOrigin != "https://${panel.host}" || defaults.deletion.demoDeadline != null && actor.email == null) return null
        return defaults.deletion.limits(now(), !actor.email.isNullOrBlank())
    }

    fun choose(choice: DeletionChoice, input: String = "") {
        val panel = mutable.value ?: return
        if (panel.stage != ClosureStage.Choose || input.length > 10 || input.any { it !in '0'..'9' }) return
        mutable.value = panel.copy(choice = choice, input = input)
    }

    fun review() {
        val panel = mutable.value ?: return
        if (panel.stage == ClosureStage.Choose && panel.valid) mutable.value = panel.copy(stage = ClosureStage.Review)
    }

    fun confirm(value: String) {
        val panel = mutable.value ?: return
        if (panel.stage == ClosureStage.Review) mutable.value = panel.copy(confirmation = value)
    }

    fun submit(reviewed: ClosurePanel, signOut: () -> Unit) {
        if (reviewed !== mutable.value || !reviewed.confirmed) return
        val sending = reviewed.copy(stage = ClosureStage.Submitting, confirmation = "")
        mutable.value = sending
        request = scope.launch {
            var attempted = false
            try {
                val current = verifiedPolicy(reviewed)
                ensureActive()
                if (changed || current == null || current != reviewed.policy || !current.allows(reviewed.days)) {
                    mutable.value = sending.copy(stage = ClosureStage.Changed)
                    return@launch
                }
                attempted = true
                client.deactivateOrganization(reviewed.days)
            } catch (e: ChatFailure) {
                ensureActive()
                // A failed read after submission cannot tell us whether everyone was signed out.
                mutable.value = sending.copy(stage = if (attempted) ClosureStage.Unconfirmed else ClosureStage.Changed, problem = e.problem)
                return@launch
            }
            ensureActive()
            mutable.value = sending.copy(stage = ClosureStage.Done)
            signOut()
        }
    }

    internal fun invalidate() {
        val panel = mutable.value ?: return
        changed = true
        if (panel.locked || panel.stage == ClosureStage.Unconfirmed) return
        request?.cancel()
        mutable.value = panel.copy(stage = ClosureStage.Changed, confirmation = "")
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.stage == ClosureStage.Review) mutable.value = panel.copy(stage = ClosureStage.Choose, confirmation = "")
        else if (!panel.locked) {
            close()
            if (panel.stage == ClosureStage.Changed || panel.stage == ClosureStage.Unconfirmed) reload()
        }
    }

    internal fun close() {
        if (mutable.value?.locked == true) return
        request?.cancel()
        mutable.value = null
    }
}
