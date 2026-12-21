package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class UserGroup(
    val id: Long, val name: String, val description: String,
    val members: Set<Long>, val subgroups: Set<Long>, val system: Boolean = false, val inactive: Boolean = false,
    val mentionPermission: GroupPermission? = null,
    val permissions: GroupPermissions = GroupPermissions(),
) {
    val displayName get() = if (system) description.ifBlank { name } else name
}

data class GroupPermission(val users: Set<Long>, val groups: Set<Long>)
data class GroupPermissions(val manage: GroupPermission? = null, val add: GroupPermission? = null,
    val remove: GroupPermission? = null, val join: GroupPermission? = null, val leave: GroupPermission? = null)

enum class GroupAction { Create, Edit, Members, Join, Leave, Deactivate, Reactivate }

data class GroupEdit(val action: GroupAction, val original: UserGroup?, val input: UserGroup) {
    val name get() = input.name.trim()
    val changed get() = when (action) {
        GroupAction.Create -> name.isNotEmpty()
        GroupAction.Edit -> name.isNotEmpty() && (name != original?.name || input.description != original.description || changedRules.isNotEmpty())
        GroupAction.Members -> input.members != original?.members || input.subgroups != original.subgroups
        else -> true
    }
    val changedRules get() = GroupRule.entries.filter { input.permission(it) != original?.permission(it) }
    fun duplicate(directory: GroupDirectory) = action in listOf(GroupAction.Create, GroupAction.Edit) &&
        directory.groups.values.any { it.id != original?.id && it.name.equals(name, true) }
}

interface GroupClient {
    suspend fun groups(): List<UserGroup>
    /** Membership used for posting decisions must also be available to guests. */
    suspend fun permissionGroups(): List<UserGroup> = groups()
    suspend fun saveGroup(edit: GroupEdit): Long
}

data class GroupDirectory(val groups: Map<Long, UserGroup>, val people: List<Person>) {
    val browser by lazy { GroupIndex(groups.values) }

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
    val settings: Change.GroupSettings? = null, val edit: GroupEdit? = null, val saving: Boolean = false,
    val profile: ProfileGroups? = null,
    val mentionAliases: Map<Long, List<String>>? = null,
) {
    val selected get() = path?.lastOrNull()?.let { directory?.groups?.get(it) }
    fun can(action: GroupAction, me: Long): Boolean {
        val data = directory ?: return false
        fun allowed(permission: GroupPermission?) = permission != null && data.allows(permission, me)
        val group = selected ?: return path?.isEmpty() == true && action == GroupAction.Create && allowed(settings?.create)
        if (group.system) return false
        val manage = allowed(settings?.manage) || allowed(group.permissions.manage)
        return when (action) {
            GroupAction.Create -> false
            GroupAction.Edit -> manage
            GroupAction.Deactivate -> manage && !group.inactive
            GroupAction.Reactivate -> manage && group.inactive
            GroupAction.Members -> !group.inactive && (manage || allowed(group.permissions.add) || allowed(group.permissions.remove))
            GroupAction.Join -> !group.inactive && me !in group.members && (manage || allowed(group.permissions.add) || allowed(group.permissions.join))
            GroupAction.Leave -> !group.inactive && me in group.members && (manage || allowed(group.permissions.remove) || allowed(group.permissions.leave))
        }
    }

    fun canChangeMember(add: Boolean, me: Long): Boolean {
        if (edit?.action == GroupAction.Create) return can(GroupAction.Create, me)
        val permission = selected?.permissions?.let { if (add) it.add else it.remove }
        return can(GroupAction.Edit, me) || (permission != null && directory?.allows(permission, me) == true)
    }
}

/** Load the directory only for an open group browser or a mention lookup. */
class UserGroups(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(GroupState())
    val state = mutable.asStateFlow()
    private var current by mutable::value
    private var request: Job? = null
    private var stale = false
    private class Suggestions(val directory: GroupDirectory, val aliases: Map<Long, List<String>>)
    private var suggestions: Suggestions? = null

    internal fun mentionGroups(): Collection<UserGroup> {
        val directory = if (current.mentionAliases != null) current.directory else suggestions?.directory
        return directory?.groups?.values.orEmpty()
    }

    /** Only a completed mention lookup can survive navigation on the same live queue.
     * Group administration and membership checks always load their own directory. */
    internal fun navigate(connected: Boolean) {
        val directory = current.directory
        val aliases = current.mentionAliases
        if (!connected) suggestions = null
        else if (directory != null && aliases != null && current.problem == null && !current.loading &&
            current.path == null && current.profile == null) suggestions = Suggestions(directory, aliases)
        close()
    }

    fun suggest() {
        if (current.path != null || current.profile != null || current.loading || current.mentionAliases != null) return
        val cached = suggestions ?: return load()
        current = current.copy(directory = cached.directory, mentionAliases = cached.aliases, problem = null)
    }

    internal fun disconnect() {
        suggestions = null
        if (current.path == null && current.profile == null && (current.directory != null || current.loading)) {
            request?.cancel()
            current = GroupState(settings = current.settings, problem = Problem.Network)
        }
    }

    fun configure(settings: Change.GroupSettings?) { current = current.copy(settings = settings) }

    fun memberships(person: Person) {
        if (current.edit != null || current.saving) return
        current = current.copy(profile = ProfileGroups(person))
        load()
    }

    fun backFromProfile() {
        val profile = current.profile ?: return
        if (current.saving) return
        current = current.copy(profile = if (profile.pending == null) null else ProfileGroups(profile.person))
    }

    fun askMembership(row: Membership) {
        val profile = current.profile ?: return
        if (current.loading || current.saving || current.problem != null || !row.editable || row !in current.memberships(client.me.id)) return
        current = current.copy(profile = ProfileGroups(profile.person, row))
    }

    fun confirmMembership() {
        val profile = current.profile ?: return
        val row = profile.pending ?: return
        if (current.loading || current.saving || current.problem != null || row !in current.memberships(client.me.id)) return
        val group = row.group
        val id = profile.person.id
        val updated = group.copy(members = if (row.direct) group.members - id else group.members + id)
        current = current.copy(saving = true, profile = profile.copy(problem = null))
        request = scope.launch {
            try {
                client.saveGroup(GroupEdit(GroupAction.Members, group, updated))
                ensureActive()
                current = current.copy(saving = false, profile = ProfileGroups(profile.person))
                load()
            } catch (error: Exception) {
                ensureActive()
                current = current.copy(saving = false, profile = profile.copy(problem = (error as? ChatFailure)?.problem ?: Problem.Server))
                if (stale) load()
            }
        }
    }

    fun begin(action: GroupAction) {
        if (current.edit != null || current.loading || current.problem != null || !current.can(action, client.me.id)) return
        val group = current.selected
        val input = group ?: UserGroup(0, "", "", emptySet(), emptySet())
        val next = when (action) {
            GroupAction.Join -> input.copy(members = input.members + client.me.id)
            GroupAction.Leave -> input.copy(members = input.members - client.me.id)
            GroupAction.Deactivate -> input.copy(inactive = true)
            GroupAction.Reactivate -> input.copy(inactive = false)
            else -> input
        }
        current = current.copy(edit = GroupEdit(action, group, next))
    }

    fun update(input: UserGroup) {
        val edit = current.edit ?: return
        if (current.saving || input.id != edit.input.id) return
        current = current.copy(edit = edit.copy(input = input), problem = null)
    }

    fun save() {
        val edit = current.edit ?: return
        val directory = current.directory ?: return
        if (current.saving || !edit.changed || edit.duplicate(directory) || !current.can(edit.action, client.me.id)) return
        val input = edit.input
        for (rule in edit.changedRules) {
            val permission = input.permission(rule) ?: return
            if (current.settings?.rules?.get(rule)?.valid(permission, directory) != true) return
        }
        if (input.subgroups.any { input.id in directory.closure(it) }) return
        if (edit.action == GroupAction.Members) {
            val before = edit.original ?: return
            if ((!before.members.containsAll(input.members) || !before.subgroups.containsAll(input.subgroups)) && !current.canChangeMember(true, client.me.id)) return
            if ((!input.members.containsAll(before.members) || !input.subgroups.containsAll(before.subgroups)) && !current.canChangeMember(false, client.me.id)) return
        }
        current = current.copy(saving = true, problem = null)
        request = scope.launch {
            try {
                val id = client.saveGroup(edit.copy(input = input.copy(name = edit.name)))
                ensureActive()
                current = current.copy(edit = null, saving = false, path = if (edit.original == null) listOf(id) else current.path)
                load()
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(saving = false, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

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
        if (current.saving) return
        if (current.edit != null) {
            current = current.copy(edit = null, problem = null)
            if (stale) load()
            return
        }
        if (path.isEmpty()) close() else current = current.copy(path = path.dropLast(1))
    }

    fun close() {
        request?.cancel()
        stale = false
        current = GroupState(settings = current.settings)
    }

    fun invalidate() {
        suggestions = null
        if (current.path != null || current.directory != null || current.loading || current.profile != null || current.problem != null) load()
    }

    fun load() {
        suggestions = null
        if (current.edit != null || current.saving) {
            stale = true
            return
        }
        stale = false
        request?.cancel()
        val mentions = current.path == null && current.profile == null
        current = current.copy(loading = true, problem = null, mentionAliases = null)
        request = scope.launch {
            try {
                val candidates = if (mentions) client.mentionPeople() else null
                val rows = candidates?.people ?: client.people()
                fun ordered() = rows.sortedWith(compareBy<Person, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
                val people = if (rows.size < 512) ordered() else withContext(Dispatchers.Default) { ordered() }
                val groups = try { client.groups() } catch (e: ChatFailure) {
                    // Guests can still mention people even when they cannot list groups.
                    ensureActive()
                    current = current.copy(directory = GroupDirectory(emptyMap(), people), loading = false, problem = e.problem,
                        mentionAliases = candidates?.aliases)
                    return@launch
                }
                val browsing = current.path != null
                fun directory() = GroupDirectory(groups.associateBy { it.id }, people).also { if (browsing) it.browser }
                val data = if (groups.size < 512) directory() else withContext(Dispatchers.Default) { directory() }
                ensureActive()
                current = current.copy(directory = data, loading = false,
                    mentionAliases = candidates?.aliases)
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(loading = false, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
