package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class GuestSetting(val level: Int) { Indicator(216), DirectWarning(348) }

internal suspend fun List<OrganizationUser>.guestRoles(): Map<Long, Boolean> {
    fun collect() = buildMap {
        for (row in this@guestRoles) if (row.role != UserRole.Unknown && !row.deleted && !row.imported)
            put(row.person.id, row.role == UserRole.Guest || row.botRole == UserRole.Guest)
    }
    return if (size < 512) collect() else withContext(Dispatchers.Default) { collect() }
}

data class GuestState(val indicator: Boolean = false, val warning: Boolean = false,
                      val guests: Set<Long> = emptySet(), val unknown: Set<Long> = emptySet(), val checked: Set<Long> = emptySet()) {
    fun recipients(chat: Conversation.Direct, me: Long) = if (!warning) emptyList() else
        chat.people.filter { it.id != me && it.id in guests }
}

/** Resolve only visible names and DM recipients. Keep roles separate from message and draft identities. */
class GuestDirectory internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val cache: WorkspaceCache) {
    private val mutable = MutableStateFlow(GuestState())
    val state = mutable.asStateFlow()
    private var level = 0
    private val visible = mutableMapOf<Long, Int>()
    private val known = linkedMapOf<Long, Boolean?>()
    private var request: Job? = null
    private var complete: Map<Long, Boolean>? = null

    internal fun apply(changes: Set<Change>) {
        val update = changes.filterIsInstance<Change.Guests>().singleOrNull()
        if (Change.Disconnected in changes || Change.AccessDenied in changes || Change.Registered in changes || Change.AccountChanged in changes ||
            Change.People in changes || update != null) {
            val reset = Change.Registered in changes || Change.Disconnected in changes || Change.AccessDenied in changes
            if (reset || update != null) {
                level = if (Change.Disconnected in changes || Change.AccessDenied in changes) 0 else update?.level ?: 0
                fun enabled(setting: GuestSetting) = level >= setting.level && update?.settings?.get(setting) == true
                mutable.value = GuestState(enabled(GuestSetting.Indicator), enabled(GuestSetting.DirectWarning))
                cache.directory.includeRoles = mutable.value.indicator || mutable.value.warning
            }
            refresh()
        }
    }

    internal fun refresh() {
        request?.cancel()
        request = null
        known.clear()
        complete = null
        publish()
        resolve()
    }

    fun watch(ids: List<Long>): () -> Unit {
        for (id in ids) visible[id] = (visible[id] ?: 0) + 1
        if (ids.any { it !in known }) resolve()
        return {
            for (id in ids) {
                val count = visible.getValue(id)
                if (count == 1) visible.remove(id) else visible[id] = count - 1
            }
        }
    }

    private fun publish() {
        mutable.value = mutable.value.copy(guests = known.filterValues { it == true }.keys,
            unknown = known.filterValues { it == null }.keys, checked = known.keys.toSet())
    }

    private fun resolve() {
        val queue = cache.queue ?: return
        if ((!mutable.value.indicator && !mutable.value.warning) || request?.isActive == true || visible.keys.all { it in known }) return
        request = scope.launch {
            // Skip names passing through on a fling. Already downloaded roles need no network wait.
            if (cache.directory.guestRoles == null && cache.users == null && complete == null) delay(80)
            else yield()
            while (cache.queue === queue) {
                val ids = visible.keys.asSequence().filterNot { it in known }.take(100).toSet()
                if (ids.isEmpty()) break
                try {
                    val index = cache.users
                    val roles = when {
                        index != null -> ids.mapNotNull(index.byId::get).guestRoles()
                        else -> cache.directory.guestRoles ?: complete ?: if (level >= 384) client.organizationUsersById(ids).guestRoles()
                            else client.organizationUsers().guestRoles()
                    }
                    ensureActive()
                    if (queue !== cache.queue) return@launch
                    if (level < 384 && index == null) complete = roles
                    for (id in ids) known[id] = roles[id]
                } catch (_: ChatFailure) {
                    ensureActive()
                    if (queue !== cache.queue) return@launch
                    for (id in ids) known[id] = null
                }
                if (known.size > 2048) known.keys.retainAll(visible.keys)
                publish()
            }
        }
    }
}
