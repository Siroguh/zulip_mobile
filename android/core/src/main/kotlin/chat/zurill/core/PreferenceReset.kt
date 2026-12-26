package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Zulip rejects privacy and security-sensitive settings for bulk updates. */
fun Preference.canReset(level: Int): Boolean = level >= 444 && when (this) {
    Preference.Language -> true
    Preference.EmailVisibility, Preference.PrivateExport, Preference.Digest, Preference.LoginEmails,
    Preference.Marketing, Preference.ProfileZone -> false
    else -> supportsDefault(level)
}

internal fun PreferenceState.resetValues(level: Int, language: Setting.Language?): Map<Preference, Setting> {
    if (level < 444) return emptyMap()
    val defaults = copy(featureLevel = level).newUserSettings().values.filterKeys { it.canReset(level) }
    return if (language != null && language in zulipLanguages) defaults + (Preference.Language to language) else defaults
}

data class ResetAudience(val active: List<Long>, val inactive: List<Long>) {
    val ids = (active + inactive).sorted()
}

enum class ResetStage { Loading, Review, Saving, Changed, Unconfirmed, Saved }

data class ResetPanel(val key: Preference, val value: Setting, val stage: ResetStage = ResetStage.Loading,
                      val audience: ResetAudience? = null, val preserve: Boolean = true,
                      val acknowledged: Boolean = false, val problem: Problem? = null) {
    val deletesDrafts get() = key == Preference.DraftSync && value == Setting.Toggle(false)
    val ready get() = stage == ResetStage.Review && audience != null && (!deletesDrafts || acknowledged)
}

class PreferenceReset internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val reload: () -> Unit) {
    private val mutable = MutableStateFlow<ResetPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var submitted = false

    internal fun open(panel: OrganizationPanel, key: Preference) {
        val value = panel.resetValues[key] ?: return
        if (mutable.value != null || panel.loading || panel.saving || panel.problem != null || !key.canReset(panel.level)) return
        verify(ResetPanel(key, value))
    }

    fun preserve(value: Boolean) {
        val current = mutable.value ?: return
        if (current.stage == ResetStage.Review) mutable.value = current.copy(preserve = value, acknowledged = false)
    }

    fun acknowledge(value: Boolean) {
        val current = mutable.value ?: return
        if (current.stage == ResetStage.Review && current.deletesDrafts) mutable.value = current.copy(acknowledged = value)
    }

    fun submit(reviewed: ResetPanel) {
        if (reviewed === mutable.value && reviewed.ready) verify(reviewed.copy(stage = ResetStage.Saving))
    }

    private fun targets(directory: List<OrganizationUser>, actor: Profile): ResetAudience? {
        val seen = HashSet<Long>()
        val active = mutableListOf<Long>()
        val inactive = mutableListOf<Long>()
        for (person in directory) {
            val id = person.person.id
            if (id <= 0 || !seen.add(id)) return null
            if (person.role == UserRole.Bot || person.system || person.deleted || person.imported) continue
            if (person.role == UserRole.Unknown || id == actor.person.id && actor.role != person.role) return null
            if (person.active) active.add(id) else inactive.add(id)
        }
        if (actor.person.id !in active) return null
        return ResetAudience(active.sorted(), inactive.sorted())
    }

    private suspend fun audience(panel: ResetPanel): ResetAudience? {
        val directory = client.organizationUsers()
        val defaults = client.organizationDefaults()
        if (defaults.newUsers.resetValues(defaults.level, defaults.resetLanguage)[panel.key] != panel.value) return null
        val actor = client.myAccount()
        if (!actor.active || actor.person.id != client.me.id || actor.role != UserRole.Owner && actor.role != UserRole.Administrator) return null
        return if (directory.size < 1000) targets(directory, actor)
            else withContext(Dispatchers.Default) { targets(directory, actor) }
    }

    private fun verify(panel: ResetPanel) {
        mutable.value = panel
        submitted = false
        request = scope.launch {
            try {
                val latest = audience(panel)
                ensureActive()
                if (latest == null || panel.audience != null && panel.audience != latest) {
                    mutable.value = panel.copy(stage = ResetStage.Changed)
                } else if (panel.stage == ResetStage.Loading) {
                    mutable.value = panel.copy(stage = ResetStage.Review, audience = latest)
                } else {
                    submitted = true
                    client.resetPreference(panel.key, panel.value, latest.ids, panel.preserve)
                    ensureActive()
                    mutable.value = panel.copy(stage = ResetStage.Saved)
                }
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = panel.copy(stage = if (submitted) ResetStage.Unconfirmed else ResetStage.Changed, problem = e.problem)
            }
        }
    }

    internal fun invalidate() {
        val panel = mutable.value ?: return
        if (submitted) return
        request?.cancel()
        mutable.value = panel.copy(stage = ResetStage.Changed, audience = null)
    }

    fun close() = close(reloadChanged = true)

    internal fun close(reloadChanged: Boolean) {
        val panel = mutable.value ?: return
        if (panel.stage == ResetStage.Saving) return
        request?.cancel()
        mutable.value = null
        if (reloadChanged && panel.stage == ResetStage.Changed) reload()
    }
}
