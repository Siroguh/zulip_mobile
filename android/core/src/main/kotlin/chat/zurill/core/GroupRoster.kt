package chat.zurill.core

/** A filter affects only the visible rows. A DM always targets the entire resolved group. */
class GroupRoster(directory: GroupDirectory, private val group: UserGroup, self: Long, muted: Set<Long>) {
    private val all: GroupRows
    val hidden: Boolean
    val incomplete: Boolean
    val recipients: List<Person>

    init {
        val ids = group.members.toMutableSet()
        val children = mutableListOf<UserGroup>()
        var missing = false
        // Walk only active paths. A shared descendant is valid, an edge back to
        // an ancestor makes the audience unreliable. Avoid recursion on deep trees.
        val seen = mutableSetOf(group.id)
        val path = mutableSetOf(group.id)
        val stack = ArrayDeque<Pair<Long, Iterator<Long>>>()
        stack.add(group.id to group.subgroups.iterator())
        while (stack.isNotEmpty()) {
            val (parent, edges) = stack.last()
            if (!edges.hasNext()) {
                stack.removeLast()
                path.remove(parent)
                continue
            }
            val id = edges.next()
            if (!seen.add(id)) {
                if (id in path) missing = true
                continue
            }
            val child = directory.groups[id]
            if (child == null || child.inactive) {
                missing = true
                continue
            }
            children.add(child)
            ids.addAll(child.members)
            if (child.subgroups.isNotEmpty()) {
                path.add(id)
                stack.add(id to child.subgroups.iterator())
            }
        }
        hidden = ids.removeAll(muted)
        val visible = directory.people.filter { ids.remove(it.id) }
        all = GroupRows(children, visible)
        ids.remove(self)
        incomplete = missing || ids.isNotEmpty()
        recipients = if (hidden || incomplete || group.inactive) emptyList() else visible.filterNot { it.id == self }
    }

    private val direct by lazy {
        GroupRows(all.groups.filter { it.id in group.subgroups }, all.people.filter { it.id in group.members })
    }

    fun matching(directOnly: Boolean, query: String) = (if (directOnly) direct else all).matching(query)
}
