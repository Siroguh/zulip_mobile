package chat.zurill.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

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

/** Keep sources in the editor only. Removing and then picking someone by hand is a new choice. */
data class InitialSubscriberDraft(val selection: InitialSubscribers, val copied: Map<Long, MemberSource>) {
    internal fun edit(next: InitialSubscribers): InitialSubscriberDraft {
        val ids = next.others.mapTo(mutableSetOf()) { it.person.id }
        return InitialSubscriberDraft(next, copied.filterKeys { it in ids })
    }
}

internal suspend fun ChatClient.checkSubscriberSources(copied: Map<Long, MemberSource>) {
    var directory: GroupDirectory? = null
    for ((source, ids) in copied.keys.groupBy(copied::getValue)) {
        if (source is MemberSource.Group && directory == null) directory = GroupDirectory(groups().associateBy { it.id }, emptyList())
        val members = sourceIds(source, directory)
        // Discovery includes private channels only through our own subscriptions.
        if (source is MemberSource.Subscribers && source.channel.private && me.id !in members) throw ChatFailure(Problem.Forbidden)
        if (!members.containsAll(ids)) throw ChatFailure(Problem.DirectoryChanged)
    }
}

private val subscriberOrder = compareBy<ChannelSubscriber, String>(String.CASE_INSENSITIVE_ORDER) { it.person.name }.thenBy { it.person.id }

/** Search data stays out of selected identities, permission checks and channel creation requests. */
data class SubscriberDirectory internal constructor(
    val candidates: Map<Long, ChannelSubscriber> = emptyMap(),
    private val emails: Map<Long, String?> = emptyMap(),
) {
    internal fun matches(id: Long, term: String) = emails[id]?.contains(term, ignoreCase = true) == true

    internal fun withEmails(updates: Map<Long, String?>?): SubscriberDirectory {
        if (emails.isEmpty() || updates?.isEmpty() == true) return this
        if (updates == null) return copy(emails = emptyMap())
        val changed = updates.filterKeys { it in emails }
        return if (changed.isEmpty()) this else copy(emails = emails + changed)
    }

    internal fun without(ids: Set<Long>) = copy(candidates = candidates - ids, emails = emails - ids)

    fun matchingSubscribers(query: String, muted: Set<Long>, selectedOnly: Set<Long>?): List<ChannelSubscriber> {
        val term = query.trim()
        val filter = term.removePrefix("#")
        val id = filter.toLongOrNull()?.takeIf { it.toString() == filter }
        val source = selectedOnly?.mapNotNull(candidates::get) ?: candidates.values
        val rows = source.filter { (user, _) -> user.id !in muted && (filter.isEmpty() || user.id == id ||
            user.name.contains(filter, true) || matches(user.id, term)) }
        return if (selectedOnly == null) rows else rows.sortedWith(subscriberOrder)
    }

    override fun toString() = "SubscriberDirectory(${candidates.size} candidates)"
}

internal fun Collection<OrganizationUser>.subscriberEmails() = buildMap {
    for (user in this@subscriberEmails) if (user.active && !user.deleted && !user.imported && user.botIdentityKnown)
        put(user.person.id, user.deliveryEmail)
}

internal suspend fun ChatClient.channelCandidates(ids: Set<Long>? = null, exclude: Set<Long> = emptySet()): SubscriberDirectory {
    val rows = if (ids != null && ids.size <= 100) organizationUsersById(ids) else organizationUsers()
    val self = me.id
    fun build(): SubscriberDirectory {
        val eligible = rows.filter { it.person.id != self && it.person.id !in exclude && it.active && !it.deleted &&
            !it.system && !it.imported && it.role != UserRole.Unknown }
        val candidates = eligible.map { ChannelSubscriber(it.person, it.role) }.sortedWith(subscriberOrder).associateBy { it.person.id }
        return SubscriberDirectory(candidates, eligible.subscriberEmails())
    }
    return if (rows.size < 512) build() else withContext(Dispatchers.Default) { build() }
}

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

// creator_id first appears at 254. From 417 the dedicated endpoint rejects duplicate names.
val subscriptionCreationLevels = 254..416

enum class CreationIssue { NameTaken, Unconfirmed }

data class ChannelChoices(val access: List<ChannelAccess>, val defaults: Boolean, val topics: Boolean,
                          val nameLimit: Int, val descriptionLimit: Int, val defaultPush: Boolean, val retention: RetentionPolicy?,
                          val code: CodeSettings? = null, val permissionRules: Boolean = false, val announcementChannel: Long? = null,
                          val subscriptionLevel: Int? = null) {
    val viaSubscription get() = subscriptionLevel != null
    val folders get() = subscriptionLevel == null || subscriptionLevel >= 389
    val topicChoices get() = TopicPolicy.entries.filter { option ->
        option == TopicPolicy.Inherit || topics && (subscriptionLevel == null || subscriptionLevel >= 392 &&
            (option != TopicPolicy.GeneralOnly || subscriptionLevel >= 404))
    }

    fun valid(input: NewChannel) = input.access in access && input.nameLength in 1..nameLimit &&
        input.descriptionLength <= descriptionLimit && (!input.defaultChannel || defaults && !input.private) &&
        (!input.announce || announcementChannel != null && !input.private) &&
        (!viaSubscription || input.subscribers == InitialSubscribers() && input.name.none { it.isISOControl() } &&
            input.description.none { it == '\n' || it == '\r' } &&
            input.permissions.isEmpty() && !input.defaultPush && input.codeTag.isEmpty()) &&
        (input.folder == null || folders && input.folder > 0) && input.topics in topicChoices && (!input.defaultPush || defaultPush) &&
        (retention != null || input.retention == MessageRetention.Inherit) && (input.codeTag.isEmpty() || code?.supports(input.codeTag) == true) &&
        (input.permissions.isEmpty() || permissionRules && !(input.private && !input.sharedHistory && ChannelRule.CreateTopic in input.permissions))
}
