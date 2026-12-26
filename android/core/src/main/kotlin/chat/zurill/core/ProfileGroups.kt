package chat.zurill.core

data class ProfileGroups(val person: Person, val pending: Membership? = null, val problem: Problem? = null)

data class Membership(val group: UserGroup, val direct: Boolean, val inherited: List<UserGroup>, val editable: Boolean) {
    val member get() = direct || inherited.isNotEmpty()
}

/** Direct membership can change independently of any inherited access. */
fun GroupState.memberships(me: Long): List<Membership> {
    val data = directory ?: return emptyList()
    val person = profile?.person ?: return emptyList()
    if (person !in data.people) return emptyList()
    val user = person.id
    val active = data.groups.filterValues { !it.inactive }
    val reachable = data.browser.memberships(user)
    return active.values.filterNot { it.system }.mapNotNull { group ->
        val direct = user in group.members
        val inherited = group.subgroups.filter { it in reachable }.mapNotNull(active::get)
        val state = copy(path = listOf(group.id))
        val editable = if (me == user) state.can(if (direct) GroupAction.Leave else GroupAction.Join, me)
            else state.canChangeMember(!direct, me)
        Membership(group, direct, inherited, editable).takeIf { it.member || editable }
    }.sortedWith(compareBy({ !it.member }, { it.group.name.lowercase() }))
}
