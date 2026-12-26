package chat.zurill.core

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

/** Use the same grants for discovery and the Join action. Inherited members can still join directly. */
internal inline fun UserGroup.canJoin(me: Long, manage: Boolean, allowed: (GroupPermission?) -> Boolean) =
    !system && !inactive && me !in members && (manage || allowed(permissions.add) || allowed(permissions.join))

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

    // Unrelated directory edits should not block saving. Recheck the identities
    // picked in this editor, including grants and changes to subgroup membership.
    internal fun sameChoices(before: GroupDirectory, after: GroupDirectory): Boolean {
        val users = mutableSetOf<Long>()
        val groups = mutableSetOf<Long>()
        fun changes(old: Set<Long>, new: Set<Long>, to: MutableSet<Long>) {
            to.addAll(new - old)
            to.addAll(old - new)
        }
        if (action == GroupAction.Create || action == GroupAction.Members) {
            changes(original?.members.orEmpty(), input.members, users)
            changes(original?.subgroups.orEmpty(), input.subgroups, groups)
        }
        for (rule in changedRules) {
            val old = original?.permission(rule)
            val new = input.permission(rule) ?: return false
            changes(old?.users.orEmpty(), new.users, users)
            changes(old?.groups.orEmpty(), new.groups, groups)
        }
        if (groups.any { before.groups[it] == null || before.groups[it] != after.groups[it] }) return false
        if (users.isEmpty()) return true
        val prior = before.people.filter { it.id in users }
        return prior.size == users.size && prior == after.people.filter { it.id in users }
    }
}

interface GroupClient {
    suspend fun groups(): List<UserGroup>
    /** Membership used for posting decisions must also be available to guests. */
    suspend fun permissionGroups(): List<UserGroup> = groups()
    suspend fun saveGroup(edit: GroupEdit): Long
}

data class GroupDirectory(val groups: Map<Long, UserGroup>, val people: List<Person>) {
    val browser by lazy { GroupIndex(groups.values) }

    fun allows(permission: GroupPermission, user: Long): Boolean {
        if (user in permission.users) return true
        val queue = ArrayDeque(permission.groups)
        val seen = mutableSetOf<Long>()
        while (queue.isNotEmpty()) {
            val id = queue.removeFirst()
            if (!seen.add(id)) continue
            val group = groups[id]?.takeUnless { it.inactive } ?: continue
            if (user in group.members) return true
            queue.addAll(group.subgroups)
        }
        return false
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

    fun recipients(id: Long, self: Long, muted: Set<Long>) =
        groups[id]?.let { GroupRoster(this, it, self, muted).recipients }.orEmpty()
}

data class GroupState(
    val directory: GroupDirectory? = null, val path: List<Long>? = null,
    val loading: Boolean = false, val problem: Problem? = null,
    val settings: Change.GroupSettings? = null, val edit: GroupEdit? = null, val saving: Boolean = false,
    val profile: ProfileGroups? = null,
    val mentionAliases: Map<Long, List<String>>? = null,
    val link: PanelLink.Group? = null,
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
            GroupAction.Join -> group.canJoin(me, manage, ::allowed)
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
class UserGroups internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                      private val cache: WorkspaceCache = WorkspaceCache(),
                                      channelPermissionsChanged: () -> Unit = {},
                                      private val muted: () -> Set<Long> = { emptySet() }) {
    val assignments = AssignedPermissions(client, scope, muted) { target ->
        if (target is PermissionTarget.Stream) channelPermissionsChanged() else invalidate()
    }
    val subscribers = MemberPicker(client, scope, muted)
    private val imported = mutableMapOf<Long, MemberSource>()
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

    /** Mention aliases are separate from the directory for browsing groups. */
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
        assignments.dismiss()
        subscribers.close()
        suggestions = null
        if (current.path == null && current.profile == null && (current.directory != null || current.loading)) {
            request?.cancel()
            current = GroupState(settings = current.settings, problem = Problem.Network)
        }
    }

    fun configure(settings: Change.GroupSettings?) { current = current.copy(settings = settings) }

    fun reviewPermissions(group: UserGroup) {
        if (current.path == null || current.loading || current.saving || current.edit != null || current.problem != null ||
            current.directory?.groups?.get(group.id) != group || (group != current.selected && !group.system)) return
        assignments.open(group)
    }

    fun memberships(person: Person) {
        if (current.edit != null || current.saving) return
        current = current.copy(profile = ProfileGroups(person))
        browse()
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
        cache.groups = null
        suggestions = null
        current = current.copy(saving = true, profile = profile.copy(problem = null))
        request = scope.launch {
            try {
                checkDirectory { fresh -> row in fresh.memberships(client.me.id) }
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

    private fun canImport() = !current.saving && current.edit?.action in listOf(GroupAction.Create, GroupAction.Members) &&
        current.canChangeMember(true, client.me.id)

    fun browseSubscribers() {
        val edit = current.edit ?: return
        if (!canImport()) return
        val people = current.directory?.people ?: return
        subscribers.open(people.filterNot { it.id in edit.input.members || it.id in edit.original?.members.orEmpty() })
    }

    fun includeSubscribers(panel: MemberPickerState, ids: Set<Long>) {
        val edit = current.edit ?: return
        val source = panel.source ?: return
        if (!canImport() || subscribers.selected(panel, ids) == null) return
        subscribers.close()
        for (id in ids) imported[id] = source
        update(edit.input.copy(members = edit.input.members + ids))
    }

    fun update(input: UserGroup) {
        val edit = current.edit ?: return
        if (current.saving || subscribers.state.value != null || input.id != edit.input.id) return
        imported.keys.retainAll(input.members)
        current = current.copy(edit = edit.copy(input = input), problem = null)
    }

    private fun GroupState.valid(edit: GroupEdit): Boolean {
        val directory = directory ?: return false
        if (selected != edit.original || !edit.changed || edit.duplicate(directory) || !can(edit.action, client.me.id)) return false
        val input = edit.input
        for (rule in edit.changedRules) {
            val permission = input.permission(rule) ?: return false
            if (settings?.rules?.get(rule)?.valid(permission, directory) != true) return false
        }
        if (input.subgroups.any { input.id in directory.closure(it) }) return false
        if (edit.action == GroupAction.Members) {
            val before = edit.original ?: return false
            if ((!before.members.containsAll(input.members) || !before.subgroups.containsAll(input.subgroups)) && !canChangeMember(true, client.me.id)) return false
            if ((!input.members.containsAll(before.members) || !input.subgroups.containsAll(before.subgroups)) && !canChangeMember(false, client.me.id)) return false
        }
        return true
    }

    // Keep edits intact on a conflict. Back reloads the directory for a new review.
    private suspend fun checkDirectory(accept: (GroupState) -> Boolean) {
        val version = cache.directoryVersion
        val people = client.people().orderedPeople()
        val groups = client.groups().associateBy { it.id }
        currentCoroutineContext().ensureActive()
        val fresh = current.copy(directory = GroupDirectory(groups, people))
        if (version != cache.directoryVersion || !accept(fresh)) {
            stale = true
            throw ChatFailure(Problem.DirectoryChanged)
        }
    }

    fun save() {
        val edit = current.edit ?: return
        val directory = current.directory ?: return
        if (current.saving || subscribers.state.value != null || !current.valid(edit)) return
        val input = edit.input
        cache.groups = null
        suggestions = null
        current = current.copy(saving = true, problem = null)
        request = scope.launch {
            try {
                for ((source, ids) in imported.keys.groupBy(imported::getValue)) {
                    if (!client.sourceIds(source).containsAll(ids)) throw ChatFailure(Problem.DirectoryChanged)
                }
                checkDirectory { fresh -> fresh.valid(edit) && edit.sameChoices(directory, requireNotNull(fresh.directory)) &&
                    imported.keys.none { it in muted() } }
                val id = client.saveGroup(edit.copy(input = input.copy(name = edit.name)))
                ensureActive()
                imported.clear()
                current = current.copy(edit = null, saving = false, path = if (edit.original == null) listOf(id) else current.path)
                load()
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(saving = false, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }

    fun open(id: Long? = null) {
        if (current.edit != null || current.saving) return
        assignments.dismiss()
        current = current.copy(path = listOfNotNull(id), link = null)
        browse()
    }

    internal fun openLinked(link: PanelLink.Group) {
        assignments.dismiss()
        // A mention lookup may contain a stale or partial directory. Ask as the chosen account.
        current = GroupState(settings = current.settings, path = listOf(link.id), link = link)
        load()
    }

    private fun browse() {
        val data = cache.groups ?: return load()
        request?.cancel()
        current = current.copy(directory = data, loading = false, problem = null, mentionAliases = null)
    }

    fun select(id: Long) {
        val path = current.path ?: return
        if (id !in path && current.directory?.groups?.containsKey(id) == true) current = current.copy(path = path + id)
    }

    fun back() {
        val path = current.path ?: return
        if (assignments.state.value != null) return assignments.close()
        if (current.saving) return
        if (subscribers.state.value != null) return subscribers.back()
        if (current.edit != null) {
            imported.clear()
            current = current.copy(edit = null, problem = null)
            if (stale) load()
            return
        }
        if (path.isEmpty() || path.size == 1 && current.link != null) close() else current = current.copy(path = path.dropLast(1))
    }

    fun close() {
        assignments.dismiss()
        subscribers.close()
        imported.clear()
        request?.cancel()
        stale = false
        current = GroupState(settings = current.settings)
    }

    fun invalidate() {
        subscribers.close()
        cache.groups = null
        suggestions = null
        if (current.path != null || current.directory != null || current.loading || current.profile != null || current.problem != null) load()
    }

    fun load() {
        suggestions = null
        val mentions = current.path == null && current.profile == null
        if (!mentions) cache.groups = null
        if (current.edit != null || current.saving) {
            stale = true
            return
        }
        stale = false
        request?.cancel()
        val version = cache.directoryVersion
        current = current.copy(loading = true, problem = null, mentionAliases = null, directory = current.directory.takeIf { current.link == null })
        request = scope.launch {
            try {
                val candidates = if (mentions) client.mentionPeople() else null
                val people = (candidates?.people ?: client.people()).orderedPeople()
                val groups = try { client.groups() } catch (e: ChatFailure) {
                    // Guests can still mention people even when they cannot list groups.
                    ensureActive()
                    current = current.copy(directory = GroupDirectory(emptyMap(), people), loading = false, problem = e.problem,
                        mentionAliases = candidates?.aliases)
                    return@launch
                }
                ensureActive()
                current.link?.let { link ->
                    if (groups.singleOrNull { it.id == link.id } == null) throw ChatFailure(Problem.Forbidden)
                }
                fun directory() = GroupDirectory(groups.associateBy { it.id }, people).also { if (!mentions) it.browser }
                val data = if (groups.size < 512) directory() else withContext(Dispatchers.Default) { directory() }
                ensureActive()
                if (!mentions && cache.queue != null && version == cache.directoryVersion && data.people.size <= 20_000 &&
                    groups.size <= 5_000 && groups.sumOf { it.members.size.toLong() + it.subgroups.size } <= 200_000) cache.groups = data
                current = current.copy(directory = data, loading = false,
                    mentionAliases = candidates?.aliases)
            } catch (e: Exception) {
                ensureActive()
                current = current.copy(loading = false, problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
        }
    }
}
