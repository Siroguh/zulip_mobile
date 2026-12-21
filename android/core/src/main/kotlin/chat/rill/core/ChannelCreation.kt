package chat.rill.core

data class ChannelSubscriber(val person: Person, val role: UserRole)

data class InitialSubscribers(val includeMe: Boolean = true, val others: List<ChannelSubscriber> = emptyList()) {
    val count get() = others.size + if (includeMe) 1 else 0

    fun valid(directory: Map<Long, ChannelSubscriber>, muted: Set<Long>) = count > 0 &&
        others.distinctBy { it.person.id }.size == others.size &&
        others.all { it.person.id !in muted && directory[it.person.id] == it }

    fun ids(me: Long): List<Long> {
        val ids = others.map { it.person.id }
        require(count > 0 && me !in ids && ids.distinct().size == ids.size)
        return if (includeMe) listOf(me) + ids else ids
    }
}

internal suspend fun ChatClient.channelCandidates() = organizationUsers().asSequence()
    .filter { it.person.id != me.id && it.active && !it.deleted && !it.system && !it.imported && it.role != UserRole.Unknown }
    .map { ChannelSubscriber(it.person, it.role) }.sortedBy { it.person.name.lowercase() }.associateBy { it.person.id }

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
    val subscribers: InitialSubscribers = InitialSubscribers(),
    val retention: MessageRetention = MessageRetention.Inherit,
    val codeTag: String = "",
    val permissions: Map<ChannelRule, GroupPermission> = emptyMap(),
) {
    val private get() = access == ChannelAccess.Private
    val nameLength get() = name.trim().let { it.codePointCount(0, it.length) }
    val descriptionLength get() = description.codePointCount(0, description.length)
    val review get() = access == ChannelAccess.Web || defaultChannel || defaultPush || subscribers.others.isNotEmpty() ||
        retention != MessageRetention.Inherit || codeTag.isNotEmpty() || permissions.isNotEmpty()

    fun withAccess(next: ChannelAccess) = copy(access = next, sharedHistory = sharedHistory && next == ChannelAccess.Private,
        announce = announce && next != ChannelAccess.Private, defaultChannel = defaultChannel && next != ChannelAccess.Private)
}

data class ChannelCreationPolicy(
    val public: GroupPermission?, val privateGroup: GroupPermission?, val web: GroupPermission?, val topics: GroupPermission?,
    val webEnabled: Boolean, val spectators: Boolean, val nameLimit: Int, val descriptionLimit: Int,
    val announcementChannel: Long? = null,
) {
    internal suspend fun resolve(client: ChatClient, pushSupported: Boolean, retention: RetentionPolicy?): ChannelChoices {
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
        return ChannelChoices(access, admin, admin || allowed(topics), nameLimit, descriptionLimit, admin && pushSupported,
            retention?.takeIf { it.customizable && role == UserRole.Owner }, announcementChannel = announcementChannel?.takeIf { it > 0 })
    }
}

data class ChannelChoices(val access: List<ChannelAccess>, val defaults: Boolean, val topics: Boolean,
                          val nameLimit: Int, val descriptionLimit: Int, val defaultPush: Boolean, val retention: RetentionPolicy?,
                          val code: CodeSettings? = null, val permissionRules: Boolean = false, val announcementChannel: Long? = null) {
    fun valid(input: NewChannel) = input.access in access && input.nameLength in 1..nameLimit &&
        input.descriptionLength <= descriptionLimit && (!input.defaultChannel || defaults && !input.private) &&
        (!input.announce || announcementChannel != null && !input.private) &&
        (topics || input.topics == TopicPolicy.Inherit) && (!input.defaultPush || defaultPush) &&
        (retention != null || input.retention == MessageRetention.Inherit) && (input.codeTag.isEmpty() || code?.supports(input.codeTag) == true) &&
        (input.permissions.isEmpty() || permissionRules && !(input.private && !input.sharedHistory && ChannelRule.CreateTopic in input.permissions))
}
