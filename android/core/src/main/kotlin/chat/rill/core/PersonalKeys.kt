package chat.rill.core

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

enum class KeyStep { Locked, Checking, Unlocked, Review, Replacing, Replaced, Unconfirmed }
enum class KeyNotice { Replaced, NotSaved, Unconfirmed }

data class PersonalKeyPanel(val profile: Profile, val step: KeyStep = KeyStep.Locked,
                            val key: PersonalKey? = null, val problem: Problem? = null)

class PersonalKeys internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                        private val storage: KeyStorage?) {
    private val mutable = MutableStateFlow<PersonalKeyPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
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

    private suspend fun recheck(profile: Profile) {
        val latest = client.myAccount()
        if (!eligible(latest) || latest.email != profile.email) throw ChatFailure(Problem.Credentials)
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
                recheck(panel.profile)
                panel.copy(step = KeyStep.Unlocked, key = key, problem = null)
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
        // Never interrupt persistence once the old credential could have been invalidated.
        if (mutable.value?.step == KeyStep.Replacing) return
        request?.cancel()
        mutable.value = null
    }
}
