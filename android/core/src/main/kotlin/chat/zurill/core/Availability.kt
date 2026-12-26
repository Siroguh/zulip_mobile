package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class UserStatus(val text: String = "", val emoji: Emoji? = null) {
    val length get() = text.codePointCount(0, text.length)
    val label get() = listOfNotNull(emoji?.label, text.takeIf { it.isNotBlank() }).joinToString(" ")
}

enum class Presence { Active, Idle, Offline }
// Missing evidence can be filled in later. Contradictory evidence must never fall back to human presence.
enum class AccountKind { Human, Bot, Conflict }
fun AccountKind?.combinedWith(other: AccountKind?): AccountKind? = when {
    this == null -> other
    other == null || this == other -> this
    else -> AccountKind.Conflict
}
data class UserAvailability(val bot: Boolean = false, val presence: Presence? = null, val status: UserStatus? = null)
data class LastSeen(val active: Long = 0, val idle: Long = 0)
data class PresencePage(val users: Map<Long, LastSeen>, val serverTime: Long, val cursor: Long)
data class PresenceConfig(val page: PresencePage, val interval: Long, val threshold: Long)
data class AvailabilityState(
    val online: Map<Long, Presence>? = null,
    val statuses: Map<Long, UserStatus> = emptyMap(),
) {
    internal fun presence(id: Long) = online?.let { it[id] ?: Presence.Offline }

    /** A missing presence entry means offline only for an identified human. */
    fun forUser(id: Long, kind: AccountKind?): UserAvailability {
        if (kind == AccountKind.Bot) return UserAvailability(bot = true)
        return UserAvailability(presence = if (kind == AccountKind.Human) presence(id) else null,
            status = statuses[id]?.takeUnless { it.label.isBlank() })
    }
}

data class StatusEditor(val input: UserStatus, val saving: Boolean = false, val problem: Problem? = null)

data class ManagedStatus(val original: UserStatus, val input: UserStatus = original, val conflict: Boolean = false) {
    val value get() = input.copy(text = input.text.trim())
    val valid get() = !conflict && input.length <= 60 && value != original

    fun refresh(latest: UserStatus): ManagedStatus {
        val textChanged = original.text != input.text
        val emojiChanged = original.emoji != input.emoji
        val overlap = textChanged && latest.text != original.text && latest.text != input.text ||
            emojiChanged && latest.emoji != original.emoji && latest.emoji != input.emoji
        return ManagedStatus(latest, UserStatus(if (textChanged) input.text else latest.text,
            if (emojiChanged) input.emoji else latest.emoji), conflict || overlap)
    }
}

interface AvailabilityClient {
    suspend fun presence(cursor: Long, input: Boolean): PresencePage
    suspend fun userStatus(id: Long): UserStatus
    suspend fun setStatus(status: UserStatus)
}

class Availability(private val client: ChatClient, private val scope: CoroutineScope,
                   private val seconds: () -> Long = { System.nanoTime() / 1_000_000_000 }) {
    private val mutable = MutableStateFlow(AvailabilityState())
    val state = mutable.asStateFlow()
    private val edit = MutableStateFlow<StatusEditor?>(null)
    val editor = edit.asStateFlow()
    private var polling: Job? = null
    private var expiry: Job? = null
    private var config: PresenceConfig? = null
    private var offset = 0L
    private var input = false
    private val seen = mutableMapOf<Long, LastSeen>()
    // Keep active timestamps past the online timeout without republishing every DM row on each ping.
    private val activeTimes = mutableMapOf<Long, Long>()
    private val activityRevision = MutableStateFlow(0L)

    private fun visibleActivity(id: Long, privacy: PrivacyState) = id > 0 && (id != client.me.id ||
        client.myKind != AccountKind.Bot && privacy.settings[Privacy.Presence] == true)

    fun lastActive(profile: Profile, kind: AccountKind?, privacy: PrivacyState): Flow<Long?>? {
        val id = profile.person.id
        if (!visibleActivity(id, privacy) || !profile.active || profile.imported || profile.role == UserRole.Bot || profile.bot != null ||
            profile.accountKind.combinedWith(kind) != AccountKind.Human || kind != AccountKind.Human) return null
        return activityRevision.map { activeTimes[id] }.distinctUntilChanged()
    }

    /** One subscription for the visible matches. Snapshot on the UI dispatcher before sorting off-thread. */
    internal fun directoryActivity(matches: List<OrganizationUser>, privacy: PrivacyState): Flow<Map<Long, Long>> =
        activityRevision.map {
            buildMap {
                for (user in matches) {
                    val id = user.person.id
                    val time = activeTimes[id] ?: continue
                    if (user.accountKind == AccountKind.Human && user.active && !user.imported && !user.deleted &&
                        !user.system && visibleActivity(id, privacy)) put(id, time)
                }
            }
        }.distinctUntilChanged()

    fun interaction() { input = true }

    internal fun reset() {
        polling?.cancel()
        expiry?.cancel()
        config = null
        seen.clear()
        activeTimes.clear()
        activityRevision.value++
        mutable.value = mutable.value.copy(online = null)
    }

    internal fun apply(changes: Set<Change>) {
        if (Change.Disconnected in changes || Change.AccessDenied in changes || Change.Registered in changes) reset()
        for (change in changes) when (change) {
            is Change.Statuses -> {
                val base = if (Change.Registered in changes) emptyMap() else mutable.value.statuses
                mutable.value = mutable.value.copy(statuses = (base + change.items).filterValues { it != UserStatus() })
            }
            is Change.PresenceStart -> start(change.config)
            is Change.Online -> merge(change.items, event = true)
            else -> Unit
        }
    }

    private fun start(settings: PresenceConfig) {
        config = settings
        offset = settings.page.serverTime - seconds()
        merge(settings.page.users)
        polling = scope.launch {
            var cursor = settings.page.cursor
            while (isActive) {
                val interacted = input
                input = false
                try {
                    val page = client.presence(cursor, interacted)
                    ensureActive()
                    cursor = page.cursor
                    offset = page.serverTime - seconds()
                    merge(page.users)
                } catch (_: ChatFailure) {
                    // Retain the cursor. Local expirations continue when a poll fails.
                }
                delay(settings.interval.coerceAtLeast(1) * 1000)
            }
        }
    }

    private fun merge(users: Map<Long, LastSeen>, event: Boolean = false) {
        val settings = config ?: return
        val now = seconds() + offset
        // The server clock and elapsed time are both rounded down to seconds between polls.
        val latest = if (event) now + 1 else now
        var changed = false
        users.forEach { (id, value) ->
            if (value.active in 1L..latest && value.active > (activeTimes[id] ?: 0L)) {
                activeTimes[id] = value.active
                changed = true
            }
            val old = seen[id] ?: LastSeen()
            seen[id] = LastSeen(maxOf(old.active, value.active), maxOf(old.idle, value.idle))
        }
        if (changed) activityRevision.value++
        expiry?.cancel()
        val cutoff = now - settings.threshold
        val current = mutableMapOf<Long, Presence>()
        var next = Long.MAX_VALUE
        seen.entries.removeAll { (id, time) ->
            val active = time.active > cutoff
            val timestamp = if (active) time.active else time.idle
            if (timestamp <= cutoff) true else {
                current[id] = if (active) Presence.Active else Presence.Idle
                next = minOf(next, timestamp - cutoff)
                false
            }
        }
        mutable.value = mutable.value.copy(online = current)
        if (current.isNotEmpty()) expiry = scope.launch { delay(next * 1000); merge(emptyMap()) }
    }

    fun open() { edit.value = StatusEditor(mutable.value.statuses[client.me.id] ?: UserStatus()) }
    fun close() { if (edit.value?.saving != true) edit.value = null }
    fun change(status: UserStatus) {
        if (edit.value?.saving == false) edit.value = StatusEditor(status)
    }
    fun save() {
        val editor = edit.value?.takeUnless { it.saving || it.input.length > 60 } ?: return
        val status = editor.input.copy(text = editor.input.text.trim())
        edit.value = editor.copy(saving = true, problem = null)
        scope.launch {
            try {
                client.setStatus(status)
                ensureActive()
                apply(setOf(Change.Statuses(mapOf(client.me.id to status))))
                edit.value = null
            } catch (e: ChatFailure) {
                edit.value = editor.copy(problem = e.problem)
            }
        }
    }
}
