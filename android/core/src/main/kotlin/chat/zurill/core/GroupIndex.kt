package chat.zurill.core

enum class GroupFilter { Active, Joined, Joinable, Roles, Deactivated }

/** In Zulip's role order. Nobody and Internet are permission values, not browsable roles. */
enum class GroupRole(val nameOnServer: String) {
    Owners("role:owners"), Administrators("role:administrators"), Moderators("role:moderators"),
    FullMembers("role:fullmembers"), Members("role:members"), Everyone("role:everyone"),
}

val UserGroup.directoryRole get() = if (system) GroupRole.entries.firstOrNull { it.nameOnServer == name } else null

/** One snapshot for browsing and choosing subgroups. Include inactive parents when
 * checking cycles, just as the final membership check does. */
class GroupIndex internal constructor(private val groups: Collection<UserGroup>) {
    private val active = mutableListOf<UserGroup>()
    private val inactive = mutableListOf<UserGroup>()
    private val roles = mutableListOf<UserGroup>()
    private val choices = mutableListOf<UserGroup>()
    private val parents = mutableMapOf<Long, MutableList<UserGroup>>()

    init {
        val ordered = groups.sortedWith(compareBy<UserGroup, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        for (group in ordered) {
            if (!group.system) (if (group.inactive) inactive else active).add(group)
            else if (!group.inactive && group.directoryRole != null) roles.add(group)
            if (!group.inactive && group.name != "role:internet" && group.name != "role:nobody") choices.add(group)
            for (child in group.subgroups) parents.getOrPut(child) { mutableListOf() }.add(group)
        }
        roles.sortBy { it.directoryRole }
    }

    /** Walk up once from direct memberships, including roles. Never cross an inactive parent. */
    internal fun memberships(user: Long): Set<Long> {
        val joined = mutableSetOf<Long>()
        for (group in groups) if (!group.inactive && user in group.members) joined.add(group.id)
        val queue = ArrayDeque(joined)
        while (queue.isNotEmpty()) for (parent in parents[queue.removeFirst()].orEmpty()) {
            if (!parent.inactive && joined.add(parent.id)) queue.add(parent.id)
        }
        return joined
    }

    /** Keep membership and grants independent of the search text and open subgroup. */
    inner class Listing(private val me: Long, private val settings: Change.GroupSettings?) {
        private val membership by lazy { memberships(me) }
        private val joined by lazy { active.filter { it.id in membership } }
        private val joinable by lazy {
            fun allowed(rule: GroupPermission?) = rule != null && (me in rule.users || rule.groups.any { it in membership })
            val manageAll = allowed(settings?.manage)
            active.filter { it.id !in membership && it.canJoin(me, manageAll || allowed(it.permissions.manage), ::allowed) }
        }
        private val visibleRoles = roles.filterNot { it.directoryRole == GroupRole.FullMembers && settings?.waitingDays == 0 }

        fun matching(filter: GroupFilter, query: String, labels: Map<GroupRole, String> = emptyMap()): List<UserGroup> {
            val rows = when (filter) {
                GroupFilter.Active -> active
                GroupFilter.Joined -> joined
                GroupFilter.Joinable -> joinable
                GroupFilter.Roles -> visibleRoles
                GroupFilter.Deactivated -> inactive
            }
            val term = query.trim()
            if (term.isEmpty()) return rows
            return rows.filter { it.name.contains(term, true) || it.description.contains(term, true) ||
                it.directoryRole?.let(labels::get)?.contains(term, true) == true }
        }
    }

    internal fun activeGroups(): List<UserGroup> = active

    /** Walk up from the edited group once instead of expanding every candidate. */
    fun candidates(id: Long): List<UserGroup> {
        if (id == 0L) return choices
        val excluded = mutableSetOf(id)
        val queue = ArrayDeque<Long>()
        queue.add(id)
        while (queue.isNotEmpty()) for (parent in parents[queue.removeFirst()].orEmpty()) {
            if (excluded.add(parent.id)) queue.add(parent.id)
        }
        return choices.filterNot { it.id in excluded }
    }
}

class GroupRows(val groups: List<UserGroup>, val people: List<Person>) {
    fun matching(query: String): GroupRows {
        val term = query.trim()
        if (term.isEmpty()) return this
        val id = term.takeIf { it.startsWith('#') }?.drop(1)?.toLongOrNull()
        return GroupRows(groups.filter { it.displayName.contains(term, true) },
            people.filter { it.id == id || it.name.contains(term, true) })
    }
}
