package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class UserGroup(
    val id: Long, val name: String, val description: String,
    val members: Set<Long>, val subgroups: Set<Long>, val system: Boolean = false, val inactive: Boolean = false,
    val mentionPermission: GroupPermission? = null,
)

data class GroupPermission(val users: Set<Long>, val groups: Set<Long>)

interface GroupClient {
    suspend fun groups(): List<UserGroup>
}

data class GroupDirectory(val groups: Map<Long, UserGroup>, val people: List<Person>) {
    fun allows(permission: GroupPermission, user: Long) = user in permission.users || permission.groups.any { id ->
        closure(id).any { groups[it]?.let { group -> !group.inactive && user in group.members } == true }
    }

    /** A role can be a subgroup. A user can be both a direct member and reachable via several paths. */
    fun closure(id: Long): Set<Long> = buildSet {
        val queue = ArrayDeque<Long>()
        queue.add(id)
        while (queue.isNotEmpty()) {
            val next = queue.removeFirst()
            if (add(next)) groups[next]?.let { queue.addAll(it.subgroups) }
        }
    }

    fun members(id: Long): List<Person> {
        val ids = closure(id).flatMapTo(mutableSetOf()) { groups[it]?.members.orEmpty() }
        return people.filter { it.id in ids }
    }

    fun recipients(id: Long, self: Long, muted: Set<Long>): List<Person> {
        val ids = mutableSetOf<Long>()
        for (next in closure(id)) {
            val group = groups[next] ?: return emptyList()
            if (group.inactive) return emptyList()
            ids.addAll(group.members)
        }
        ids.remove(self)
        if (ids.any { it in muted }) return emptyList()
        return people.filter { it.id in ids }.takeIf { it.size == ids.size }.orEmpty()
    }
}

data class GroupState(
    val directory: GroupDirectory? = null, val path: List<Long>? = null,
    val loading: Boolean = false, val problem: Problem? = null,
) {
    val selected get() = path?.lastOrNull()?.let { directory?.groups?.get(it) }
}

/** Load the directory only for an open group browser or a mention lookup. */
class UserGroups(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(GroupState())
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var request: Job? = null

    fun open(id: Long? = null) {
        current = current.copy(path = listOfNotNull(id))
        load()
    }

    fun select(id: Long) {
        val path = current.path ?: return
        if (id !in path && current.directory?.groups?.containsKey(id) == true) current = current.copy(path = path + id)
    }

    fun back() {
        val path = current.path ?: return
        if (path.isEmpty()) close() else current = current.copy(path = path.dropLast(1))
    }

    fun close() {
        request?.cancel()
        current = GroupState()
    }

    fun invalidate() {
        if (current.path != null || current.directory != null || current.loading) load()
    }

    fun load() {
        request?.cancel()
        current = current.copy(loading = true, problem = null)
        request = scope.launch {
            try {
                val people = client.people().sortedBy { it.name.lowercase() }
                val groups = try { client.groups() } catch (e: ChatFailure) {
                    // Guests can still mention people even when they cannot list groups.
                    ensureActive()
                    current = current.copy(directory = GroupDirectory(emptyMap(), people), loading = false, problem = e.problem)
                    return@launch
                }
                ensureActive()
                current = current.copy(directory = GroupDirectory(groups.associateBy { it.id }, people), loading = false)
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(loading = false, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
