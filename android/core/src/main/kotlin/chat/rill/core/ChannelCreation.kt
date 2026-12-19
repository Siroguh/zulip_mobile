package chat.rill.core

data class NewChannel(
    val name: String = "",
    val description: String = "",
    val access: ChannelAccess = ChannelAccess.Organization,
    val sharedHistory: Boolean = false,
    val announce: Boolean = false,
    val folder: Long? = null,
    val topics: TopicPolicy = TopicPolicy.Inherit,
    val defaultChannel: Boolean = false,
    val defaultPush: Boolean = false,
) {
    val private get() = access == ChannelAccess.Private
    val nameLength get() = name.trim().let { it.codePointCount(0, it.length) }
    val descriptionLength get() = description.codePointCount(0, description.length)
    val review get() = access == ChannelAccess.Web || defaultChannel || defaultPush

    fun withAccess(next: ChannelAccess) = copy(access = next, sharedHistory = sharedHistory && next == ChannelAccess.Private,
        announce = announce && next != ChannelAccess.Private, defaultChannel = defaultChannel && next != ChannelAccess.Private)
}

data class ChannelCreationPolicy(
    val public: GroupPermission?, val privateGroup: GroupPermission?, val web: GroupPermission?, val topics: GroupPermission?,
    val webEnabled: Boolean, val spectators: Boolean, val nameLimit: Int, val descriptionLimit: Int,
) {
    internal suspend fun resolve(client: ChatClient, pushSupported: Boolean): ChannelChoices {
        val role = client.currentRole()
        val admin = role == UserRole.Administrator || role == UserRole.Owner
        val me = client.me.id
        var directory: GroupDirectory? = null
        suspend fun allowed(permission: GroupPermission?): Boolean {
            if (permission == null || role in setOf(UserRole.Guest, UserRole.Bot, UserRole.Unknown)) return false
            if (me in permission.users) return true
            if (permission.groups.isEmpty()) return false
            val groups = directory ?: GroupDirectory(client.groups().associateBy { it.id }, emptyList()).also { directory = it }
            return groups.allows(permission, me)
        }
        val access = buildList {
            if (allowed(public)) add(ChannelAccess.Organization)
            if (allowed(privateGroup)) add(ChannelAccess.Private)
            if (ChannelAccess.Organization in this && webEnabled && spectators && allowed(web)) add(ChannelAccess.Web)
        }
        return ChannelChoices(access, admin, admin || allowed(topics), nameLimit, descriptionLimit, admin && pushSupported)
    }
}

data class ChannelChoices(val access: List<ChannelAccess>, val defaults: Boolean, val topics: Boolean,
                          val nameLimit: Int, val descriptionLimit: Int, val defaultPush: Boolean) {
    fun valid(input: NewChannel) = input.access in access && input.nameLength in 1..nameLimit &&
        input.descriptionLength <= descriptionLimit && (!input.defaultChannel || defaults && !input.private) &&
        (topics || input.topics == TopicPolicy.Inherit) && (!input.defaultPush || defaultPush)
}
