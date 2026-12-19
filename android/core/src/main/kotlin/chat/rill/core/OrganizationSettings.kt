package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class OrganizationDefaults(val retention: RetentionPolicy, val welcome: WelcomeSettings = WelcomeSettings(), val level: Int = 0)

data class OrganizationPanel(
    val policy: RetentionPolicy? = null, val owner: Boolean = false, val loading: Boolean = false,
    val saving: Boolean = false, val problem: Problem? = null, val failed: Problem? = null,
    val changed: Boolean = false, val welcome: WelcomeSettings? = null, val level: Int = 0,
) {
    val canChangeRetention get() = owner && policy?.customizable == true && problem == null
}

class OrganizationSettings(private val client: ChatClient, private val scope: CoroutineScope,
                           private val updated: (RetentionPolicy) -> Unit) {
    private val mutable = MutableStateFlow<OrganizationPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    val onboarding = Onboarding(client, scope) { open() }
    val linkifiers = Linkifiers(client, scope)

    fun openLinkifiers() {
        val panel = mutable.value ?: return
        if (!panel.saving && !panel.loading) linkifiers.open(panel.level)
    }

    fun editWelcome() {
        val panel = mutable.value ?: return
        if (!panel.saving && !panel.loading) panel.welcome?.let { onboarding.open(it) }
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        linkifiers.apply(changes)
        if (Change.Registered !in changes && Change.AccountChanged !in changes && Change.Onboarding !in changes && changes.none { it is Change.Retention }) return
        if (onboarding.state.value != null) {
            onboarding.refresh()
            return
        }
        if (panel.saving || panel.loading) stale = true else open()
    }

    fun open() {
        val panel = mutable.value ?: OrganizationPanel()
        if (panel.loading || panel.saving) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch { refresh(panel) }
    }

    private suspend fun snapshot(): OrganizationPanel {
        val defaults = client.organizationDefaults()
        val role = client.currentRole()
        val welcome = defaults.welcome.takeIf { !it.empty && (role == UserRole.Owner || role == UserRole.Administrator) }
        return OrganizationPanel(defaults.retention, role == UserRole.Owner, welcome = welcome, level = defaults.level)
    }

    private suspend fun refresh(before: OrganizationPanel, requested: MessageRetention? = null, failure: Problem? = null) {
        do {
            stale = false
            val result = try {
                val latest = snapshot()
                val changed = before.policy != null && (before.policy != latest.policy || before.owner != latest.owner)
                val applied = requested != null && latest.policy?.organization == requested
                latest.copy(changed = changed && !applied, failed = if (requested == null || applied || changed) null else failure ?: Problem.Server)
            } catch (e: ChatFailure) { OrganizationPanel(problem = e.problem) }
            currentCoroutineContext().ensureActive()
            if (!stale) {
                mutable.value = result
                result.policy?.let(updated)
            }
        } while (stale)
    }

    fun changeRetention(reviewed: OrganizationPanel, next: MessageRetention) {
        if (reviewed !== mutable.value || !reviewed.canChangeRetention || reviewed.saving || reviewed.loading ||
            next == MessageRetention.Inherit || next == reviewed.policy?.organization) return
        mutable.value = reviewed.copy(saving = true, failed = null)
        request = scope.launch {
            val failure = try {
                val current = snapshot()
                ensureActive()
                if (!stale && current.canChangeRetention && current.policy == reviewed.policy) client.setOrganizationRetention(next)
                null
            } catch (e: ChatFailure) { e.problem }
            ensureActive()
            refresh(reviewed, next, failure)
        }
    }

    fun close() {
        if (mutable.value?.saving == true) return
        onboarding.close()
        linkifiers.close()
        request?.cancel()
        mutable.value = null
    }
}
