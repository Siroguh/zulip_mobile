package chat.zurill.core

enum class BotKind { Generic, Incoming, Outgoing, Embedded, Unknown }

data class BotPolicy(val create: GroupPermission? = null, val incoming: GroupPermission? = null,
                     val legacy: Int? = null, val domain: String? = null) {
    suspend fun creationKinds(actor: OrganizationUser, groups: suspend () -> List<UserGroup>): List<BotKind> {
        var snapshot: List<UserGroup>? = null
        suspend fun directory() = snapshot ?: groups().also { snapshot = it }
        return when {
            permits(actor, BotKind.Generic, ::directory) -> listOf(BotKind.Incoming, BotKind.Generic, BotKind.Outgoing)
            permits(actor, BotKind.Incoming, ::directory) -> listOf(BotKind.Incoming)
            else -> emptyList()
        }
    }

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

private val addressPart = Regex("[a-zA-Z0-9_!#$%&'*+/=?^`{|}~-]+")
fun validBotUsername(input: String) = input.split('.').all(addressPart::matches)

val OrganizationUser.botUsername get() = botEmail?.substringBefore('@')?.removeSuffix("-bot").orEmpty()

fun OrganizationUser.canOwn(bot: OrganizationUser) = person.id != bot.botOwner && active && !deleted && !imported &&
    role != UserRole.Bot && role != UserRole.Unknown

sealed interface BotEdit : UserMutation {
    data class Name(val name: String) : BotEdit
    data class Address(val username: String, val domain: String) : BotEdit
    data class Role(val role: UserRole) : BotEdit
    data class Owner(val user: OrganizationUser) : BotEdit
    class Picture(bytes: ByteArray) : BotEdit {
        val png = bytes.copyOf()
    }
    data class Webhook(val original: WebhookConfig, val updated: WebhookConfig) : BotEdit

    val action: UserAction get() = when (this) {
        is Name -> UserAction.Rename
        is Address -> UserAction.BotAddress
        is Role -> UserAction.ChangeRole
        is Owner -> UserAction.BotOwner
        is Picture -> UserAction.BotPicture
        is Webhook -> UserAction.Webhook
    }

    fun valid(panel: UsersPanel, me: Long, bot: OrganizationUser, editor: UserAction = action): Boolean {
        if (bot.role != UserRole.Bot || editor != action || action !in panel.actions(me, bot)) return false
        return when (this) {
            is Name -> name == name.trim() && validFullName(name) && name != bot.person.name
            is Address -> validBotUsername(username) && username != bot.botUsername && domain == panel.botDomain
            is Role -> role != bot.botRole && role in panel.roles(me, bot)
            is Owner -> panel.current(user) && user.canOwn(bot)
            is Picture -> png.isNotEmpty() && png.size <= panel.avatarMiB * 1048576L
            is Webhook -> updated.valid && updated == updated.normalized && updated != original
        }
    }
}

/** Transient dialog data. Never include the API key in generated diagnostics. */
class BotKey(val value: String) {
    override fun toString() = "BotKey([redacted])"
}

data class BotKeyPanel(val key: BotKey? = null, val confirming: Boolean = false, val rotating: Boolean = false,
                       val replaced: Boolean = false, val uncertain: Boolean = false)
