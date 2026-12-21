package chat.rill.core

/** One snapshot for browsing and choosing subgroups. Include inactive parents when
 * checking cycles, just as the final membership check does. */
class GroupIndex internal constructor(groups: Collection<UserGroup>) {
    private val active = mutableListOf<UserGroup>()
    private val inactive = mutableListOf<UserGroup>()
    private val choices = mutableListOf<UserGroup>()
    private val parents = mutableMapOf<Long, MutableList<Long>>()

    init {
        val ordered = groups.sortedWith(compareBy<UserGroup, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
        for (group in ordered) {
            if (!group.system) (if (group.inactive) inactive else active).add(group)
            if (!group.inactive && group.name != "role:internet" && group.name != "role:nobody") choices.add(group)
            for (child in group.subgroups) parents.getOrPut(child) { mutableListOf() }.add(group.id)
        }
    }

    fun matching(deactivated: Boolean, query: String): List<UserGroup> {
        val rows = if (deactivated) inactive else active
        val term = query.trim()
        if (term.isEmpty()) return rows
        return rows.filter { it.name.contains(term, true) || it.description.contains(term, true) }
    }

    /** Walk up from the edited group once instead of expanding every candidate. */
    fun candidates(id: Long): List<UserGroup> {
        if (id == 0L) return choices
        val excluded = mutableSetOf(id)
        val queue = ArrayDeque<Long>()
        queue.add(id)
        while (queue.isNotEmpty()) for (parent in parents[queue.removeFirst()].orEmpty()) {
            if (excluded.add(parent)) queue.add(parent)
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
