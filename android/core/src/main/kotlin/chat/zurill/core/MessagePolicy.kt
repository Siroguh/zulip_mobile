package chat.zurill.core

enum class HistoryAccess { None, Moves, All }

data class DeleteGroups(val any: GroupPermission? = null, val own: GroupPermission? = null)

data class MessagePolicy(
    val level: Int = -1,
    val editing: Boolean = false,
    val editLimit: Long? = null,
    val deleteLimit: Long? = null,
    val history: HistoryAccess = HistoryAccess.None,
    val receipts: Boolean = false,
    val delete: DeleteGroups = DeleteGroups(),
    val legacyOwn: Int? = null,
    val clockOffset: Long = 0,
    val move: MovePolicy = MovePolicy(),
    val broadcast: GroupPermission? = null,
    val legacyBroadcast: Int? = null,
    val direct: DirectRules? = null,
) {
    fun now() = System.currentTimeMillis() / 1000 + clockOffset

    fun editable(message: Message, me: Long, at: Long = now()) = editing && message.sender.id == me &&
        message.widget == null && (editLimit == null || at - message.timestamp < editLimit)

    fun canInspect(message: Message, me: Long, detail: Detail) = when (detail) {
        Detail.Edit -> editable(message, me)
        Detail.Readers -> receipts
        Detail.Reactions -> !message.collapsed && message.reactions.isNotEmpty()
        Detail.History -> history == HistoryAccess.All || history == HistoryAccess.Moves && message.conversation is Conversation.Thread
        else -> true
    }
}

enum class DeleteAccess { Unavailable, None, Own, Any }
data class MessageAccess(val delete: DeleteAccess, val move: MessageMove? = null)

fun MessagePolicy.deletable(message: Message, access: DeleteAccess, at: Long = now()) = access == DeleteAccess.Any ||
    access == DeleteAccess.Own && (deleteLimit == null || at - message.timestamp < deleteLimit)

/** Resolve only while a menu is open or a deletion is being confirmed. Realm and channel
 * grants are additive. An unrestricted grant bypasses the sender's time limit. */
suspend fun ChatClient.deleteAccess(message: Message, policy: MessagePolicy, now: () -> Long = policy::now): DeleteAccess =
    deleteAccess(message, policy, MessageCheck(this, policy), now)

internal suspend fun ChatClient.deleteAccess(message: Message, policy: MessagePolicy, check: MessageCheck, now: () -> Long = policy::now): DeleteAccess {
    if (policy.level < 0) return DeleteAccess.None
    val actor = me.id
    val channel = (message.conversation as? Conversation.Thread)?.channel
    // Even an organization-wide moderator can't modify messages in an archived channel.
    val info = if (channel == null) null else try {
        check.channel(channel.id)
    } catch (failure: ChatFailure) {
        if (failure.problem == Problem.Forbidden) return DeleteAccess.Unavailable
        throw failure
    }
    val legacyRole = if (policy.level < 291) check.role() else null
    val admin = legacyRole == UserRole.Owner || legacyRole == UserRole.Administrator
    if (policy.level < 281 && admin) return DeleteAccess.Any
    if (check.allows(policy.delete.any)) return DeleteAccess.Any
    val local = info?.delete?.takeIf { policy.level >= 407 }
    if (check.allows(local?.any)) return DeleteAccess.Any
    if (!policy.deletable(message, DeleteAccess.Own, now())) return DeleteAccess.None
    val moderator = admin || legacyRole == UserRole.Moderator
    val legacy = policy.level < 291 && when (policy.legacyOwn) {
        1 -> moderator || legacyRole == UserRole.Member
        2 -> admin
        3 -> moderator || check.directory().groups.values.any { it.system && it.name == "role:fullmembers" && actor in it.members }
        4 -> moderator
        5 -> true
        else -> false
    }
    if (!legacy && !check.allows(policy.delete.own) && !check.allows(local?.own)) return DeleteAccess.None
    if (message.sender.id == actor) return DeleteAccess.Own
    val sender = subscriptionUsers(message.sender.id).singleOrNull { it.person.id == message.sender.id }
    return if (sender?.role == UserRole.Bot && sender.botOwner == actor) DeleteAccess.Own else DeleteAccess.None
}
