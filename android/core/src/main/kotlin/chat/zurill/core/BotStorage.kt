package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class BotStorageNotice { Changed, Saved, Deleted, Unconfirmed }

/** Values are opaque strings that may contain credentials. Keep them out of diagnostics and saved state. */
class BotEntries(val values: Map<String, String>) {
    val keys = values.keys.sorted()
    val characters = values.entries.sumOf { (key, value) ->
        key.codePointCount(0, key.length).toLong() + value.codePointCount(0, value.length)
    }
}

class BotEntryChange internal constructor(val key: String, val before: String?, val after: String?)

data class BotStoragePanel(val entries: BotEntries? = null, val review: BotEntryChange? = null,
                           val busy: Boolean = false, val problem: Problem? = null, val notice: BotStorageNotice? = null)

class BotStorage internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<BotStoragePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    private fun eligible(profile: Profile) = profile.person.id == client.me.id && profile.active && profile.role == UserRole.Bot

    internal fun open(profile: Profile) {
        if (mutable.value == null && eligible(profile)) load()
    }

    fun refresh() {
        val panel = mutable.value ?: return
        if (!panel.busy && panel.review == null) load()
    }

    fun review(panel: BotStoragePanel, key: String, value: String?, creating: Boolean) {
        val entries = panel.entries ?: return
        if (mutable.value !== panel || panel.busy || panel.review != null) return
        val before = entries.values[key]
        if (creating != (before == null) || before == value || creating && key.isBlank()) return
        if ('\u0000' in key || value?.contains('\u0000') == true) return
        mutable.value = panel.copy(review = BotEntryChange(key, before, value), problem = null, notice = null)
    }

    fun cancelReview() {
        val panel = mutable.value ?: return
        if (!panel.busy) mutable.value = panel.copy(review = null)
    }

    fun submit(panel: BotStoragePanel) {
        if (mutable.value === panel && !panel.busy && panel.review != null) load(panel.review)
    }

    private suspend fun read(): BotEntries {
        val data = client.botStorage()
        return if (data.size < 512 && data.values.none { it.length > 4096 }) BotEntries(data)
            else withContext(Dispatchers.Default) { BotEntries(data) }
    }

    private fun load(change: BotEntryChange? = null) {
        mutable.value = BotStoragePanel(busy = true)
        request = scope.launch {
            var attempted = false
            val result = try {
                if (!eligible(client.myAccount())) throw ChatFailure(Problem.Forbidden)
                val latest = read()
                ensureActive()
                when {
                    change == null -> BotStoragePanel(latest)
                    latest.values[change.key] != change.before -> BotStoragePanel(latest, notice = BotStorageNotice.Changed)
                    else -> {
                        attempted = true
                        val error = try {
                            client.writeBotEntry(change.key, change.after)
                            null
                        } catch (e: ChatFailure) {
                            if (e.problem == Problem.Forbidden || e.problem == Problem.Credentials) throw e
                            e.problem
                        }
                        ensureActive()
                        val updated = read()
                        val notice = when {
                            updated.values[change.key] != change.after -> BotStorageNotice.Unconfirmed
                            change.after == null -> BotStorageNotice.Deleted
                            else -> BotStorageNotice.Saved
                        }
                        BotStoragePanel(updated, notice = notice, problem = error.takeIf { notice == BotStorageNotice.Unconfirmed })
                    }
                }
            } catch (e: ChatFailure) {
                BotStoragePanel(problem = e.problem, notice = BotStorageNotice.Unconfirmed.takeIf { attempted })
            }
            ensureActive()
            mutable.value = result
        }
    }

    fun clear() {
        request?.cancel()
        mutable.value = null
    }
}
