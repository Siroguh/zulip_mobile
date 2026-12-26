package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class PersonalKey(val value: String) {
    override fun toString() = "PersonalKey([redacted])"
}

data class KeyReplacement(val key: PersonalKey, val saved: Boolean)

/** Hold the active sign-in slot through the single server write and the encrypted local write. */
fun interface KeyStorage {
    suspend fun replace(client: ChatClient, reviewed: PersonalKey): KeyReplacement
}

enum class KeyStep { Locked, Checking, Unlocked, Review, Replacing, Replaced, Unconfirmed, ExportReview, Exported }
enum class KeyNotice { Replaced, NotSaved, Unconfirmed }

data class PersonalKeyPanel(val profile: Profile, val step: KeyStep = KeyStep.Locked,
                            val key: PersonalKey? = null, val problem: Problem? = null, val exportSite: String? = null)

class PersonalKeys internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                        private val storage: KeyStorage?) {
    private val mutable = MutableStateFlow<PersonalKeyPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var destination: (suspend (ByteArray) -> Unit)? = null
    private var hidden = false
    private val revision = MutableStateFlow(0)
    val generation = revision.asStateFlow()
    private val outcome = MutableStateFlow<KeyNotice?>(null)
    val notice = outcome.asStateFlow()
    fun dismissNotice() { outcome.value = null }

    internal fun open(profile: Profile) {
        if (storage == null || mutable.value != null || !eligible(profile)) return
        hidden = false
        mutable.value = PersonalKeyPanel(profile)
    }

    private fun eligible(profile: Profile) = profile.person.id == client.me.id && profile.active && profile.role != UserRole.Bot

    private suspend fun recheck(profile: Profile): Profile {
        val latest = client.myAccount()
        if (!eligible(latest) || latest.email != profile.email) throw ChatFailure(Problem.Credentials)
        return latest
    }

    private fun exportSite(profile: Profile): String? {
        val email = profile.email ?: return null
        if (!eligible(profile) || client.myKind == AccountKind.Bot || profile.accountKind == AccountKind.Bot ||
            profile.imported || email != email.trim() || !validNewEmail(email)) return null
        return client.webOrigin.takeIf { it.httpsOrigin() == it }
    }

    fun canExport(panel: PersonalKeyPanel) = panel.exportSite == null &&
        (panel.step == KeyStep.Locked || panel.step == KeyStep.Unlocked || panel.step == KeyStep.Replaced) &&
        exportSite(panel.profile) != null

    /** Drop any revealed key before leaving for the picker. Each destination needs a new challenge. */
    fun reviewExport(panel: PersonalKeyPanel) {
        if (mutable.value !== panel || !canExport(panel)) return
        val site = exportSite(panel.profile) ?: return
        mutable.value = PersonalKeyPanel(panel.profile, KeyStep.ExportReview, exportSite = site)
    }

    fun exportTo(review: PersonalKeyPanel, write: suspend (ByteArray) -> Unit) {
        if (mutable.value !== review || review.step != KeyStep.ExportReview) return
        destination = write
        mutable.value = review.copy(step = KeyStep.Locked, problem = null)
    }

    fun pickerFailed(review: PersonalKeyPanel) {
        if (mutable.value === review && review.step == KeyStep.ExportReview)
            mutable.value = review.copy(problem = Problem.Storage)
    }

    private suspend fun export(panel: PersonalKeyPanel, latest: Profile, key: PersonalKey): PersonalKeyPanel {
        val site = exportSite(latest) ?: throw ChatFailure(Problem.Credentials)
        if (site != panel.exportSite) throw ChatFailure(Problem.Credentials)
        if (key.value.isEmpty() || key.value.any { it.isWhitespace() || it.isISOControl() }) throw ChatFailure(Problem.Server)
        val write = destination ?: throw ChatFailure(Problem.Storage)
        destination = null
        val bytes = "[api]\nemail=${latest.email}\nkey=${key.value}\nsite=$site\n".encodeToByteArray()
        return try {
            write(bytes)
            panel.copy(step = KeyStep.Exported, problem = null)
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            panel.copy(step = KeyStep.ExportReview, problem = Problem.Storage)
        } finally {
            bytes.fill(0)
        }
    }

    fun password(panel: PersonalKeyPanel, username: String, password: String) {
        if (username.isBlank() || password.isEmpty()) return
        unlock(panel) { client.unlockPersonalKey(username.trim(), password) }
    }

    /** Called only by the successful Android device authentication callback for this challenge. */
    fun deviceAuthenticated(panel: PersonalKeyPanel) = unlock(panel) { client.unlockPersonalKey(null, null) }

    private fun unlock(panel: PersonalKeyPanel, read: suspend () -> PersonalKey) {
        if (mutable.value !== panel || panel.step != KeyStep.Locked) return
        mutable.value = panel.copy(step = KeyStep.Checking, problem = null)
        request = scope.launch {
            val result = try {
                val key = read()
                val latest = recheck(panel.profile)
                ensureActive()
                if (panel.exportSite != null) export(panel, latest, key)
                else panel.copy(step = KeyStep.Unlocked, key = key, problem = null)
            } catch (e: ChatFailure) { panel.copy(problem = e.problem) }
            ensureActive()
            mutable.value = result
        }
    }

    fun review() {
        val panel = mutable.value ?: return
        if (panel.step == KeyStep.Unlocked) mutable.value = panel.copy(step = KeyStep.Review)
    }

    fun replace(panel: PersonalKeyPanel) {
        val key = panel.key ?: return
        if (storage == null || mutable.value !== panel || panel.step != KeyStep.Review) return
        mutable.value = panel.copy(step = KeyStep.Replacing, key = null)
        request = scope.launch {
            var attempted = false
            val result = try {
                recheck(panel.profile)
                ensureActive()
                if (hidden) return@launch
                attempted = true
                val replacement = storage.replace(client, key)
                PersonalKeyPanel(panel.profile, KeyStep.Replaced, replacement.key, Problem.Storage.takeUnless { replacement.saved })
            } catch (e: ChatFailure) {
                PersonalKeyPanel(panel.profile, if (attempted) KeyStep.Unconfirmed else KeyStep.Locked, problem = e.problem)
            } finally {
                if (hidden) mutable.value = null
            }
            ensureActive()
            if (!hidden) mutable.value = result
            if (attempted) {
                outcome.value = when {
                    result.step == KeyStep.Unconfirmed -> KeyNotice.Unconfirmed
                    result.problem == Problem.Storage -> KeyNotice.NotSaved
                    hidden -> KeyNotice.Replaced
                    else -> null
                }
                revision.value++
            }
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        when (panel.step) {
            KeyStep.Review -> mutable.value = panel.copy(step = KeyStep.Unlocked)
            KeyStep.Replacing -> Unit
            else -> clear()
        }
    }

    fun clear() {
        hidden = true
        destination = null
        // Never interrupt persistence once the old credential could have been invalidated.
        if (mutable.value?.step == KeyStep.Replacing) return
        request?.cancel()
        mutable.value = null
    }
}
