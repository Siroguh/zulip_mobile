package chat.zurill.core

/** Only named groups have a public membership endpoint. Roles and inline grants are read-only. */
class WorkplaceMembership internal constructor(private val grants: OrganizationGrants) {
    private val choices = grants.choices
    private val directory = choices.directory
    private val rule = grants.rules.workplace
    // User and group requests can straddle a role change. A stale owners group
    // must not give a newly demoted administrator the owner's grants.
    private val roleConsistent = directory.groups.values.filter { it.system && it.name == "role:owners" }.all {
        (choices.me in it.members) == (choices.actor == UserRole.Owner)
    }
    private val included = buildMap<Long, UserGroup> {
        val pending = ArrayDeque(rule?.groups.orEmpty())
        while (pending.isNotEmpty()) {
            val id = pending.removeFirst()
            if (id in this) continue
            val group = directory.groups[id]?.takeUnless { it.inactive } ?: continue
            put(id, group)
            pending.addAll(group.subgroups)
        }
    }
    private val complete = rule != null && included.keys.containsAll(rule.groups) &&
        included.values.all { included.keys.containsAll(it.subgroups) }
    val groups = included.values.filterNot { it.system }.sortedBy { it.name.lowercase() }

    fun allowed(group: UserGroup, add: Boolean): Boolean {
        if (!complete || !roleConsistent || grants.level < 477 || group.system || included[group.id] != group ||
            choices.actor !in setOf(UserRole.Owner, UserRole.Administrator)) return false
        val permissions = group.permissions
        return listOfNotNull(grants.rules.values[OrganizationRule.ManageGroups], permissions.manage,
            if (add) permissions.add else permissions.remove).any { directory.allows(it, choices.me) }
    }

    fun people(group: UserGroup, query: String): List<Person> {
        val add = allowed(group, true)
        val (members, others) = directory.people.filter { it.id !in choices.muted && it.id !in choices.bots &&
            (add || it.id in group.members) && (it.name.contains(query, true) || it.id.toString() == query) }
            .partition { it.id in group.members }
        return members + others
    }

    fun review(group: UserGroup, person: Person): WorkplaceChange? {
        val add = person.id !in group.members
        if (!allowed(group, add) || person.id in choices.muted || person.id in choices.bots || person !in directory.people) return null
        val other = person.id in rule!!.users || included.values.any { it.id != group.id && person.id in it.members }
        return WorkplaceChange(group, person, add, other)
    }

    internal fun matches(before: OrganizationGrants, change: WorkplaceChange): Boolean =
        grants.level == before.level && choices.me == before.choices.me && choices.actor == before.choices.actor &&
            rule == before.rules.workplace && included == before.workplace.included &&
            grants.rules.values[OrganizationRule.ManageGroups] == before.rules.values[OrganizationRule.ManageGroups] &&
            (change.person.id in choices.guests) == (change.person.id in before.choices.guests) &&
            review(change.group, change.person) == change
}

data class WorkplaceChange internal constructor(val group: UserGroup, val person: Person, val add: Boolean, val otherMembership: Boolean) {
    internal val updated get() = group.copy(members = if (add) group.members + person.id else group.members - person.id)
}
