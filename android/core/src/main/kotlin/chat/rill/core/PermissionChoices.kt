package chat.rill.core

data class PermissionChoices<R>(
    val directory: GroupDirectory, val editable: Map<R, PermissionOptions>, val guests: Set<Long>,
    val muted: Set<Long>, val me: Long, val actor: UserRole,
) {
    fun choices(rule: R): GroupDirectory {
        val allowGuests = editable[rule]?.everyone == true
        return directory.copy(people = directory.people.filter { it.id !in muted && (allowGuests || it.id !in guests) })
    }

    fun valid(rule: R, value: GroupPermission, before: GroupPermission? = null): Boolean {
        val options = editable[rule] ?: return false
        if (value == before || !options.valid(value, directory)) return false
        val people = choices(rule).people.mapTo(mutableSetOf()) { it.id }
        return (value.users - before?.users.orEmpty()).all { it in people }
    }

    /** A confirmation describes a specific set of people and groups, including nested groups. */
    internal fun sameAudience(before: PermissionChoices<R>, rule: R, value: GroupPermission): Boolean {
        if (me != before.me || actor != before.actor || editable[rule] != before.editable[rule]) return false
        val ids = value.users
        val groups = value.groups.flatMapTo(mutableSetOf()) { directory.closure(it) }
        return groups.all { directory.groups[it] != null && directory.groups[it] == before.directory.groups[it] } &&
            directory.people.filter { it.id in ids } == before.directory.people.filter { it.id in ids } &&
            ids.none { (it in muted) != (it in before.muted) || (it in guests) != (it in before.guests) }
    }
}

internal suspend fun <R> ChatClient.permissionChoices(rules: Map<R, PermissionOptions>, muted: Set<Long>): PermissionChoices<R> {
    val groups = groups().associateBy { it.id }
    val users = organizationUsers().filter { it.active && !it.deleted && !it.imported && !it.system && it.role != UserRole.Unknown }
    val people = users.map { it.person }.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
    val guests = users.filter { it.role == UserRole.Guest || it.botRole == UserRole.Guest }.mapTo(mutableSetOf()) { it.person.id }
    val actor = users.singleOrNull { it.person.id == me.id }?.role ?: UserRole.Unknown
    return PermissionChoices(GroupDirectory(groups, people), rules, guests, muted, me.id, actor)
}
