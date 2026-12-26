package chat.zurill.core

enum class ChannelAccess { Private, Organization, Web }
enum class TopicPolicy { Inherit, AllowEmpty, RequireName, GeneralOnly }

val ChannelInfo.access get() = when {
    webPublic -> ChannelAccess.Web
    channel.private -> ChannelAccess.Private
    else -> ChannelAccess.Organization
}

fun ChannelInfo.withAccess(value: ChannelAccess) = copy(
    channel = channel.copy(private = value == ChannelAccess.Private),
    webPublic = value == ChannelAccess.Web,
    sharedHistory = value != ChannelAccess.Private,
)

fun ChannelInfo.broadensAccess(before: ChannelInfo) = when {
    access == ChannelAccess.Web && before.access != ChannelAccess.Web -> true
    access == ChannelAccess.Organization && before.access == ChannelAccess.Private -> true
    else -> sharedHistory && !before.sharedHistory
}

data class ChannelEditPolicy(
    val access: List<ChannelAccess> = emptyList(), val topics: Boolean = false, val protectedHistory: Boolean = false,
    val generalOnly: Boolean = false,
) {
    fun topicChoices(current: TopicPolicy) = TopicPolicy.entries.filter { option ->
        option == current || option == TopicPolicy.Inherit || topics && (option != TopicPolicy.GeneralOnly || generalOnly)
    }

    fun allows(before: ChannelInfo, after: ChannelInfo): Boolean {
        if (after.access != before.access && after.access !in access) return false
        if (after.topics !in topicChoices(before.topics)) return false
        if (after.webPublic && after.channel.private || !after.channel.private && !after.sharedHistory) return false
        return after.sharedHistory || !before.sharedHistory || protectedHistory
    }
}

internal suspend fun ChatClient.channelEditPolicy(info: ChannelInfo, policy: ChannelCreationPolicy?, role: UserRole,
                                                  level: Int, directory: suspend () -> GroupDirectory): ChannelEditPolicy {
    suspend fun allows(grant: GroupPermission?) = grant != null && (me.id in grant.users ||
        grant.groups.isNotEmpty() && directory().allows(grant, me.id))
    val access = buildList {
        if (info.channel.private || info.isDefault != true && allows(policy?.privateGroup)) add(ChannelAccess.Private)
        if (!info.channel.private || allows(policy?.public)) add(ChannelAccess.Organization)
        if (info.webPublic || ChannelAccess.Organization in this && policy?.webEnabled == true && policy.spectators && allows(policy.web))
            add(ChannelAccess.Web)
    }
    val topics = level >= 392 && (role == UserRole.Administrator || role == UserRole.Owner || allows(policy?.topics))
    val grant = info.createTopic
    val protected = level < 441 || grant != null && grant.users.isEmpty() && grant.groups.singleOrNull()?.let { id ->
        directory().groups[id]?.let { it.system && it.name == "role:everyone" }
    } == true
    return ChannelEditPolicy(access, topics, protected, level >= 404)
}
