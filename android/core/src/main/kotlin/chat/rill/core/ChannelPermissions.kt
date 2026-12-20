package chat.rill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class ChannelRule(val level: Int) {
    Post(333), CreateTopic(441), Administer(325), Subscribe(357), Add(342), Remove(320),
    Resolve(402), MoveWithin(396), MoveAcross(396), DeleteOwn(407), DeleteAny(407),
}

fun ChannelInfo.permission(rule: ChannelRule): GroupPermission? = when (rule) {
    ChannelRule.Post -> post
    ChannelRule.CreateTopic -> createTopic
    ChannelRule.Administer -> permissions.administer
    ChannelRule.Subscribe -> permissions.subscribe
    ChannelRule.Add -> permissions.add
    ChannelRule.Remove -> permissions.remove
    ChannelRule.Resolve -> move.resolve
    ChannelRule.MoveWithin -> move.within
    ChannelRule.MoveAcross -> move.across
    ChannelRule.DeleteOwn -> delete.own
    ChannelRule.DeleteAny -> delete.any
}

fun ChannelInfo.withPermission(rule: ChannelRule, value: GroupPermission) = when (rule) {
    ChannelRule.Post -> copy(post = value)
    ChannelRule.CreateTopic -> copy(createTopic = value)
    ChannelRule.Administer -> copy(permissions = permissions.copy(administer = value))
    ChannelRule.Subscribe -> copy(permissions = permissions.copy(subscribe = value))
    ChannelRule.Add -> copy(permissions = permissions.copy(add = value))
    ChannelRule.Remove -> copy(permissions = permissions.copy(remove = value))
    ChannelRule.Resolve -> copy(move = move.copy(resolve = value))
    ChannelRule.MoveWithin -> copy(move = move.copy(within = value))
    ChannelRule.MoveAcross -> copy(move = move.copy(across = value))
    ChannelRule.DeleteOwn -> copy(delete = delete.copy(own = value))
    ChannelRule.DeleteAny -> copy(delete = delete.copy(any = value))
}

data class ChannelPermissionChoices(
    val directory: GroupDirectory, val editable: Map<ChannelRule, PermissionOptions>,
    val guests: Set<Long>, val muted: Set<Long>, val me: Long,
) {
    fun initial(rule: ChannelRule): GroupPermission? {
        val options = editable[rule] ?: return null
        return if (options.default in setOf("channel_creator", "stream_creator_or_nobody")) GroupPermission(setOf(me), emptySet())
        else options.initial(directory, me)
    }

    fun choices(rule: ChannelRule): GroupDirectory {
        val allowGuests = editable[rule]?.everyone == true
        return directory.copy(people = directory.people.filter { it.id !in muted && (allowGuests || it.id !in guests) })
    }

    fun valid(rule: ChannelRule, value: GroupPermission, before: GroupPermission? = null): Boolean {
        val options = editable[rule] ?: return false
        if (value == before || !options.valid(value, directory)) return false
        val people = choices(rule).people.mapTo(mutableSetOf()) { it.id }
        return (value.users - before?.users.orEmpty()).all { it in people }
    }

    fun valid(input: NewChannel) = input.permissions.all { (rule, value) ->
        !(rule == ChannelRule.CreateTopic && input.private && !input.sharedHistory) && valid(rule, value)
    }

    /** A confirmation describes a specific set of people and groups, including nested groups. */
    internal fun sameAudience(before: ChannelPermissionChoices, rule: ChannelRule, value: GroupPermission): Boolean {
        if (editable[rule] != before.editable[rule]) return false
        val ids = value.users
        val groups = value.groups.flatMapTo(mutableSetOf()) { directory.closure(it) }
        return groups.all { directory.groups[it] == before.directory.groups[it] } &&
            directory.people.filter { it.id in ids } == before.directory.people.filter { it.id in ids } &&
            ids.none { (it in muted) != (it in before.muted) || (it in guests) != (it in before.guests) }
    }
}

data class ChannelPermissions(
    val info: ChannelInfo, val joined: Boolean, val rules: List<ChannelRule>, val options: ChannelPermissionChoices,
) {
    val directory get() = options.directory
    val editable get() = options.editable
    fun valid(rule: ChannelRule, value: GroupPermission) = options.valid(rule, value, info.permission(rule))

    internal fun stillMatches(before: ChannelPermissions, rule: ChannelRule, value: GroupPermission): Boolean {
        val old = info.permission(rule) ?: return false
        if (!valid(rule, value) || old != before.info.permission(rule) ||
            info.channel != before.info.channel || info.sharedHistory != before.info.sharedHistory ||
            info.webPublic != before.info.webPublic || joined != before.joined) return false
        return options.sameAudience(before.options, rule, old) && options.sameAudience(before.options, rule, value)
    }
}

internal suspend fun ChatClient.channelPermissions(id: Long, level: Int, settings: Change.GroupSettings?, muted: Set<Long>): ChannelPermissions {
    val info = channelInfo(id)
    if (info.channel.id != id) throw ChatFailure(Problem.Server)
    val joined = subscriptions().any { it.channel.id == id }
    val rules = ChannelRule.entries.filter { level >= it.level && info.permission(it) != null }
    return ChannelPermissions(info, joined, rules, channelPermissionChoices(level, settings, muted, info, joined))
}

internal suspend fun ChatClient.channelPermissionChoices(level: Int, settings: Change.GroupSettings?, muted: Set<Long>,
                                                      info: ChannelInfo? = null, joined: Boolean = false): ChannelPermissionChoices {
    val groups = groups().associateBy { it.id }
    val users = organizationUsers().filter { it.active && !it.deleted && !it.imported && !it.system && it.role != UserRole.Unknown }
    val people = users.map { it.person }.sortedWith(compareBy({ it.name.lowercase() }, { it.id }))
    val guests = users.filter { it.role == UserRole.Guest || it.botRole == UserRole.Guest }.mapTo(mutableSetOf()) { it.person.id }
    val directory = GroupDirectory(groups, people)
    val actor = users.singleOrNull { it.person.id == me.id }?.role
    val admin = actor == UserRole.Owner || actor == UserRole.Administrator
    fun allows(grant: GroupPermission?) = grant != null && directory.allows(grant, me.id)
    val manage = admin || (actor == UserRole.Member || actor == UserRole.Moderator) && (info == null || allows(info.permissions.administer))
    val content = info == null || joined || !info.channel.private || allows(info.permissions.add) || allows(info.permissions.subscribe)
    val editable = settings?.channelRules.orEmpty().filterKeys { rule ->
        val supported = if (info == null) level >= 417 else level >= 326 && info.permission(rule) != null
        supported && level >= rule.level && manage && (level >= 349 || content) && when (rule) {
            ChannelRule.CreateTopic -> info == null || info.sharedHistory
            ChannelRule.Subscribe, ChannelRule.Add -> content
            ChannelRule.DeleteAny, ChannelRule.DeleteOwn -> admin || allows(settings?.setDeletePolicy)
            else -> true
        }
    }
    currentCoroutineContext().ensureActive()
    return ChannelPermissionChoices(directory, editable, guests, muted, me.id)
}
