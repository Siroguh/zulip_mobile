package chat.zurill.core

enum class GroupRule { Manage, Add, Remove, Join, Leave, Mention }

data class PermissionOptions(
    val systemOnly: Boolean, val everyone: Boolean, val internet: Boolean, val nobody: Boolean,
    val roles: Set<String>, val default: String, val allowFullMembers: Boolean = true,
) {
    fun accepts(group: UserGroup): Boolean {
        if (group.inactive) return false
        if (!group.system) return !systemOnly
        if (roles.isNotEmpty() && group.name !in roles) return false
        return when (group.name) {
            "role:internet" -> internet
            "role:nobody" -> nobody
            "role:everyone" -> everyone
            "role:fullmembers" -> allowFullMembers
            else -> true
        }
    }

    fun initial(directory: GroupDirectory, me: Long): GroupPermission? {
        if (default == "group_creator") return GroupPermission(setOf(me), emptySet())
        val group = directory.groups.values.find { it.system && it.name == default } ?: return null
        return GroupPermission(emptySet(), setOf(group.id))
    }

    fun valid(value: GroupPermission, directory: GroupDirectory): Boolean {
        val count = value.users.size + value.groups.size
        if (count == 0 || (systemOnly && (count != 1 || value.users.isNotEmpty()))) return false
        return value.groups.all { id ->
            val group = directory.groups[id] ?: return false
            accepts(group) && (count == 1 || group.name !in exclusive)
        }
    }

    fun toggle(value: GroupPermission, group: UserGroup, directory: GroupDirectory): GroupPermission {
        if (group.id in value.groups) return value.copy(groups = value.groups - group.id)
        if (systemOnly || group.name in exclusive) return GroupPermission(emptySet(), setOf(group.id))
        return value.copy(groups = combinable(value.groups, directory) + group.id)
    }

    fun toggle(value: GroupPermission, person: Person, directory: GroupDirectory): GroupPermission {
        val users = if (person.id in value.users) value.users - person.id else value.users + person.id
        return GroupPermission(users, combinable(value.groups, directory))
    }

    private fun combinable(ids: Set<Long>, directory: GroupDirectory) = ids.filterNot { directory.groups[it]?.name in exclusive }.toSet()
    private companion object { val exclusive = setOf("role:internet", "role:nobody", "role:everyone") }
}

fun UserGroup.permission(rule: GroupRule): GroupPermission? = when (rule) {
    GroupRule.Manage -> permissions.manage
    GroupRule.Add -> permissions.add
    GroupRule.Remove -> permissions.remove
    GroupRule.Join -> permissions.join
    GroupRule.Leave -> permissions.leave
    GroupRule.Mention -> mentionPermission
}

fun UserGroup.withPermission(rule: GroupRule, value: GroupPermission?): UserGroup = when (rule) {
    GroupRule.Manage -> copy(permissions = permissions.copy(manage = value))
    GroupRule.Add -> copy(permissions = permissions.copy(add = value))
    GroupRule.Remove -> copy(permissions = permissions.copy(remove = value))
    GroupRule.Join -> copy(permissions = permissions.copy(join = value))
    GroupRule.Leave -> copy(permissions = permissions.copy(leave = value))
    GroupRule.Mention -> copy(mentionPermission = value)
}
