package chat.rill.core

enum class BotKind { Generic, Incoming, Outgoing, Embedded, Unknown }

data class BotPolicy(val create: GroupPermission? = null, val incoming: GroupPermission? = null,
                     val legacy: Int? = null) {
    suspend fun permits(actor: OrganizationUser, kind: BotKind, groups: suspend () -> List<UserGroup>): Boolean {
        if (actor.role in setOf(UserRole.Guest, UserRole.Bot, UserRole.Unknown) || !actor.active) return false
        if (legacy != null) return actor.role == UserRole.Owner || actor.role == UserRole.Administrator ||
            legacy == 1 || legacy == 2 && kind == BotKind.Incoming
        val options = listOfNotNull(create, incoming.takeIf { kind == BotKind.Incoming })
        val id = actor.person.id
        if (options.any { id in it.users }) return true
        if (options.none { it.groups.isNotEmpty() }) return false
        val directory = GroupDirectory(groups().associateBy { it.id }, emptyList())
        return options.any { directory.allows(it, id) }
    }
}

enum class BotOwnerState { Unchanged, Transfer, Unknown }

/** Transient dialog data. Never include the API key in generated diagnostics. */
class BotKey(val value: String) {
    override fun toString() = "BotKey([redacted])"
}

data class BotKeyPanel(val key: BotKey? = null, val confirming: Boolean = false, val rotating: Boolean = false,
                       val replaced: Boolean = false, val uncertain: Boolean = false)
