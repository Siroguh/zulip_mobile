package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class GuestSetting(val level: Int) { Indicator(216), DirectWarning(348) }

internal data class DirectoryLabel(val guest: Boolean?, val kind: AccountKind?)

private fun OrganizationUser.directoryLabel(): DirectoryLabel {
    val guest = if (role == UserRole.Unknown || deleted || imported) null else role == UserRole.Guest || botRole == UserRole.Guest
    return DirectoryLabel(guest, accountKind)
}

internal suspend fun List<OrganizationUser>.directoryLabels(): Map<Long, DirectoryLabel> {
    fun collect() = associate { it.person.id to it.directoryLabel() }
    return if (size < 512) collect() else withContext(Dispatchers.Default) { collect() }
}

data class GuestState(val indicator: Boolean = false, val warning: Boolean = false,
                      val guests: Set<Long> = emptySet(), val unknown: Set<Long> = emptySet(), val checked: Set<Long> = emptySet(),
                      val accountKinds: Map<Long, AccountKind> = emptyMap()) {
    fun recipients(chat: Conversation.Direct, me: Long) = if (!warning) emptyList() else
        chat.people.filter { it.id != me && it.id in guests }
}

/** Resolve only visible names and DM recipients. Keep roles separate from message and draft identities. */
class GuestDirectory internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val cache: WorkspaceCache) {
    private val mutable = MutableStateFlow(GuestState())
    val state = mutable.asStateFlow()
    private var level = 0
    private val guestWatches = mutableMapOf<Long, Int>()
    private val presenceWatches = mutableMapOf<Long, Int>()
    private val visible get() = if (mutable.value.indicator || mutable.value.warning) guestWatches.keys + presenceWatches.keys
        else presenceWatches.keys
    private val known = linkedMapOf<Long, DirectoryLabel?>()
    private val nameLookups = mutableMapOf<Any, Set<Long>>()
    private var request: Job? = null
    private var complete: Map<Long, DirectoryLabel>? = null

    internal fun apply(changes: Set<Change>) {
        val update = changes.filterIsInstance<Change.Guests>().singleOrNull()
        if (Change.Disconnected in changes || Change.AccessDenied in changes || Change.Registered in changes || Change.AccountChanged in changes ||
            Change.People in changes || update != null) {
            val reset = Change.Registered in changes || Change.Disconnected in changes || Change.AccessDenied in changes
            if (reset || update != null) {
                level = if (Change.Disconnected in changes || Change.AccessDenied in changes) 0
                    else update?.level ?: changes.filterIsInstance<Change.UserPolicy>().singleOrNull()?.level ?: 0
                fun enabled(setting: GuestSetting) = level >= setting.level && update?.settings?.get(setting) == true
                mutable.value = GuestState(enabled(GuestSetting.Indicator), enabled(GuestSetting.DirectWarning))
                cache.directory.includeRoles = level > 0 || changes.any { it is Change.PresenceStart }
            }
            refresh()
        }
    }

    internal fun refresh() {
        request?.cancel()
        request = null
        known.clear()
        nameLookups.clear()
        complete = null
        publish()
        resolve()
    }

    fun watch(ids: List<Long>) = watch(ids, guestWatches)

    fun authenticatedKind(id: Long) = client.myKind.takeIf { id == client.me.id }

    /** Inbox and older DMs already fetch users to fill missing names. Keep their labels too. */
    internal suspend fun peopleById(ids: Set<Long>): List<Person> {
        val queue = cache.queue ?: return client.peopleById(ids)
        if (level == 0) return client.peopleById(ids)
        val version = cache.directoryVersion
        val token = Any()
        nameLookups[token] = ids
        try {
            if (level < 384) return cache.directory.load(client).filter { it.id in ids }
            val index = cache.users
            val rows = if (index != null) ids.mapNotNull(index.byId::get) else client.organizationUsersById(ids)
            val labels = rows.directoryLabels()
            currentCoroutineContext().ensureActive()
            if (queue !== cache.queue || version != cache.directoryVersion) throw ChatFailure(Problem.DirectoryChanged)
            if (token in nameLookups) {
                for (id in ids) known[id] = labels[id]
                publish()
            }
            return rows.map { it.person }.filter { it.id in ids }
        } finally {
            if (nameLookups.remove(token) != null) resolve()
        }
    }

    fun watchPresence(id: Long): () -> Unit {
        // A later directory read can fill a gap left by an earlier partial or failed batch.
        if (id in known && known[id]?.kind == null &&
            (cache.users?.byId?.get(id)?.accountKind ?: cache.directory.labels?.get(id)?.kind) != null) known.remove(id)
        return watch(listOf(id), presenceWatches)
    }

    private fun watch(ids: List<Long>, watches: MutableMap<Long, Int>): () -> Unit {
        for (id in ids) watches[id] = (watches[id] ?: 0) + 1
        if (ids.any { it !in known }) resolve()
        return {
            for (id in ids) {
                val count = watches.getValue(id)
                if (count == 1) watches.remove(id) else watches[id] = count - 1
            }
        }
    }

    private fun publish() {
        if (known.size > 2048) known.keys.retainAll(visible)
        mutable.value = mutable.value.copy(guests = known.filterValues { it?.guest == true }.keys,
            unknown = known.filterValues { it?.guest == null }.keys, checked = known.keys.toSet(),
            accountKinds = buildMap { for ((id, label) in known) label?.kind?.let { put(id, it) } })
    }

    private fun resolve() {
        val queue = cache.queue ?: return
        if (request?.isActive == true || visible.all { it in known }) return
        request = scope.launch {
            // Skip names passing through on a fling. Already downloaded roles need no network wait.
            if (cache.directory.labels == null && cache.users == null && complete == null) delay(80)
            else yield()
            while (cache.queue === queue) {
                val ids = visible.asSequence().filterNot { id -> id in known || nameLookups.values.any { id in it } }.take(100).toSet()
                if (ids.isEmpty()) break
                try {
                    val index = cache.users
                    val roles = when {
                        index != null -> ids.mapNotNull(index.byId::get).directoryLabels()
                        else -> cache.directory.labels ?: complete ?: if (level >= 384) client.organizationUsersById(ids).directoryLabels()
                            else client.organizationUsers().directoryLabels()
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
                publish()
            }
        }
    }
}
