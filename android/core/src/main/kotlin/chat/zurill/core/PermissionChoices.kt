package chat.zurill.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Eligible rows for one open rule. Removing an unavailable grant must remain
 * possible even when its name is hidden or the search matches no one. */
class PermissionList(directory: GroupDirectory, options: PermissionOptions, hidden: Set<Long>) {
    private val all: GroupRows

    init {
        val (roles, groups) = directory.groups.values.filter(options::accepts).partition { it.system }
        val visible = if (options.systemOnly) emptyList() else directory.people.filterNot { it.id in hidden }
        all = GroupRows(roles + groups, visible)
    }

    private val people by lazy { all.people.mapTo(mutableSetOf()) { it.id } }

    fun matching(query: String) = all.matching(query)

    fun unavailableUsers(value: GroupPermission) = value.users.filterNot { it in people }
}

data class PermissionChoices<R>(
    val directory: GroupDirectory, val editable: Map<R, PermissionOptions>, val guests: Set<Long>,
    val muted: Set<Long>, val me: Long, val actor: UserRole,
    val bots: Set<Long> = emptySet(),
) {
    fun choices(rule: R): GroupDirectory {
        val allowGuests = editable[rule]?.everyone == true
        return directory.copy(people = directory.people.filter { it.id !in muted && (allowGuests || it.id !in guests) })
    }

    fun valid(rule: R, value: GroupPermission, before: GroupPermission? = null): Boolean {
        val options = editable[rule] ?: return false
        if (value == before || !options.valid(value, directory)) return false
        val added = value.users.toMutableSet()
        added.removeAll(before?.users.orEmpty())
        if (added.isEmpty()) return true
        if (added.any { it in muted || !options.everyone && it in guests }) return false
        for (person in directory.people) if (added.remove(person.id) && added.isEmpty()) return true
        return false
    }

    /** A confirmation describes a specific set of people and groups, including nested groups. */
    internal fun sameAudience(before: PermissionChoices<R>, rule: R, value: GroupPermission): Boolean {
        return editable[rule] == before.editable[rule] && sameAudience(before, value)
    }

    internal fun sameAudience(before: PermissionChoices<R>, value: GroupPermission): Boolean {
        if (me != before.me || actor != before.actor) return false
        val ids = value.users
        val groups = value.groups.flatMapTo(mutableSetOf()) { directory.closure(it) }
        return groups.all { directory.groups[it] != null && directory.groups[it] == before.directory.groups[it] } &&
            (ids.isEmpty() || directory.people.filter { it.id in ids } == before.directory.people.filter { it.id in ids }) &&
            ids.none { (it in muted) != (it in before.muted) || (it in guests) != (it in before.guests) }
    }
}

internal suspend fun <R> ChatClient.permissionChoices(rules: Map<R, PermissionOptions>, muted: Set<Long>) =
    permissionChoices(rules, muted, groups().associateBy { it.id }, organizationUsers(), me.id)

internal suspend fun <R> permissionChoices(rules: Map<R, PermissionOptions>, muted: Set<Long>, directory: Map<Long, UserGroup>,
                                           rows: List<OrganizationUser>, self: Long): PermissionChoices<R> {
    fun build(): PermissionChoices<R> {
        val users = rows.filter { it.active && !it.deleted && !it.imported && !it.system && it.role != UserRole.Unknown }
        val people = users.map { it.person }.sortedWith(compareBy<Person, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        val guests = users.filter { it.role == UserRole.Guest || it.botRole == UserRole.Guest }.mapTo(mutableSetOf()) { it.person.id }
        val actor = users.singleOrNull { it.person.id == self }?.role ?: UserRole.Unknown
        val bots = users.filter { it.role == UserRole.Bot }.mapTo(mutableSetOf()) { it.person.id }
        return PermissionChoices(GroupDirectory(directory, people), rules, guests, muted, self, actor, bots)
    }
    return if (rows.size < 512) build() else withContext(Dispatchers.Default) { build() }
}
