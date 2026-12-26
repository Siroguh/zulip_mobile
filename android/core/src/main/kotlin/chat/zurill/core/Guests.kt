package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class GuestSetting(val level: Int) { Indicator(216), DirectWarning(348) }

internal data class DirectoryLabel(val guest: Boolean?, val kind: AccountKind?)

private fun OrganizationUser.directoryLabel(): DirectoryLabel {
    val guest = if (role == UserRole.Unknown || deleted || imported) null else role == UserRole.Guest || botRole == UserRole.Guest
    return DirectoryLabel(guest, accountKind)
}

internal suspend fun List<OrganizationUser>.directoryLabels(): Map<Long, DirectoryLabel> {
    fun collect() = buildMap<Long, DirectoryLabel> {
        for (row in this@directoryLabels) {
            val id = row.person.id
            val label = row.directoryLabel()
            val previous = get(id)
            put(id, if (previous == null) label else DirectoryLabel(label.guest.takeIf { it == previous.guest },
                previous.kind.combinedWith(label.kind)))
        }
    }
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
    // Supplemental identities never count as a guest-role lookup. A null records a completed profile read.
    private val identities = mutableMapOf<Long, AccountKind?>()
    private var header: Long? = null
    private var profileRequest: Job? = null
    private val nameLookups = mutableMapOf<Any, Set<Long>>()
    private var request: Job? = null
    private var complete: Map<Long, DirectoryLabel>? = null

    internal fun apply(changes: Set<Change>) {
        val update = changes.filterIsInstance<Change.Guests>().singleOrNull()
        val kinds = changes.filterIsInstance<Change.AccountKinds>().singleOrNull()?.items.orEmpty()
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
            refresh(if (Change.Disconnected in changes || Change.AccessDenied in changes) emptyMap() else kinds)
        } else if (kinds.isNotEmpty()) {
            for ((id, kind) in kinds) identities[id] = identities[id].combinedWith(kind)
            publish()
        }
    }

    internal fun refresh(kinds: Map<Long, AccountKind> = emptyMap()) {
        request?.cancel()
        request = null
        profileRequest?.cancel()
        profileRequest = null
        identities.clear()
        identities.putAll(kinds)
        known.clear()
        nameLookups.clear()
        complete = null
        publish()
        resolve()
    }

    fun watch(ids: List<Long>) = watch(ids, guestWatches)

    fun authenticatedKind(id: Long) = client.myKind.takeIf { id == client.me.id }

    private fun cachedLabel(id: Long) = cache.users?.byId?.get(id)?.directoryLabel() ?: cache.directory.labels?.get(id) ?: complete?.get(id)

    internal fun learnProfile(profile: Profile) {
        val id = profile.person.id
        if (cache.queue == null || id <= 0) return
        cachedLabel(id)?.let { remember(id, it) }
        identities[id] = identities[id].combinedWith(profile.accountKind)
        if (id == header) profileRequest?.cancel()
        publish()
    }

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
                for (id in ids) remember(id, labels[id])
                publish()
            }
            return rows.map { it.person }.filter { it.id in ids }
        } finally {
            if (nameLookups.remove(token) != null) resolve()
        }
    }

    fun watchPresence(id: Long, inHeader: Boolean = false): () -> Unit {
        val dispose = watch(listOf(id), presenceWatches)
        // A later directory read can fill a gap or reveal a conflict when reopening a cached DM.
        val cached = cachedLabel(id)
        if (cached != null && (id in known || id in identities) && known[id] != cached) {
            remember(id, cached)
            publish()
        }
        if (!inHeader) return dispose
        if (header != id) profileRequest?.cancel()
        header = id
        resolveHeader()
        return {
            dispose()
            if (header == id) {
                header = null
                profileRequest?.cancel()
                profileRequest = null
            }
        }
    }

    private fun remember(id: Long, label: DirectoryLabel?) {
        val kind = known[id]?.kind.combinedWith(label?.kind)
        known[id] = DirectoryLabel(label?.guest, kind)
    }

    // One metadata-only GET for an unresolved open one-to-one DM, never one per scrolling row.
    private fun resolveHeader() {
        val id = header ?: return
        val queue = cache.queue ?: return
        if (id <= 0 || level < 1 || known[id] == null || id in identities || mutable.value.accountKinds[id] != null ||
            authenticatedKind(id) != null || profileRequest?.isActive == true) return
        profileRequest = scope.launch {
            val kind = try { client.profileKind(id) } catch (_: ChatFailure) { null }
            ensureActive()
            if (queue !== cache.queue || header != id) return@launch
            identities[id] = identities[id].combinedWith(kind)
            publish()
        }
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
        if (identities.size > 2048) identities.keys.retainAll(visible)
        mutable.value = mutable.value.copy(guests = known.filterValues { it?.guest == true }.keys,
            unknown = known.filterValues { it?.guest == null }.keys, checked = known.keys.toSet(),
            accountKinds = buildMap<Long, AccountKind> {
                for ((id, label) in known) label?.kind?.let { put(id, it) }
                for ((id, kind) in identities) get(id).combinedWith(kind)?.let { put(id, it) }
            })
        resolveHeader()
    }

    private fun needsLookup(id: Long) = id !in known && (identities[id] == null || id in guestWatches &&
        (mutable.value.indicator || mutable.value.warning))

    private fun resolve() {
        val queue = cache.queue ?: return
        if (request?.isActive == true || visible.none(::needsLookup)) return
        request = scope.launch {
            // Skip names passing through on a fling. Already downloaded roles need no network wait.
            if (cache.directory.labels == null && cache.users == null && complete == null) delay(80)
            else yield()
            while (cache.queue === queue) {
                val ids = visible.asSequence().filter(::needsLookup).filterNot { id -> nameLookups.values.any { id in it } }.take(100).toSet()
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
                    for (id in ids) remember(id, roles[id])
                } catch (_: ChatFailure) {
                    ensureActive()
                    if (queue !== cache.queue) return@launch
                    for (id in ids) if (id !in known) known[id] = null
                }
                publish()
            }
        }
    }
}
