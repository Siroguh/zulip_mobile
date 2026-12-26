package chat.zurill.core

data class ChannelEmailOptions(
    val showSender: Boolean = true,
    val includeFooter: Boolean = false,
    val includeQuotes: Boolean = false,
    val preferHtml: Boolean = false,
)

/** A gateway address grants posting access. Keep the opaque part only in the open dialog. */
class ChannelEmailAddress private constructor(private val local: String, private val domain: String) {
    override fun toString() = "ChannelEmailAddress([redacted])"

    fun format(options: ChannelEmailOptions) = buildString {
        append(local)
        if (options.showSender) append(".show-sender")
        if (options.includeFooter) append(".include-footer")
        if (options.includeQuotes) append(".include-quotes")
        if (options.preferHtml) append(".prefer-html")
        append('@').append(domain)
    }

    companion object {
        private val label = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
        private val tags = setOf("show-sender", "include-footer", "include-quotes", "prefer-text", "prefer-html")

        fun parse(value: String): ChannelEmailAddress {
            if (value.length !in 3..1024 || value.count { it == '@' } != 1) throw ChatFailure(Problem.Server)
            val domain = value.substringAfter('@')
            var local = value.substringBefore('@')
            // Zulip accepts legacy '+' separators. Preserve any IMAP prefix and the exact token.
            while (true) {
                val separator = local.lastIndexOfAny(charArrayOf('.', '+'))
                if (separator < 0 || local.substring(separator + 1) !in tags) break
                local = local.substring(0, separator)
            }
            if (!validBotUsername(local) || domain.length > 253 || !domain.split('.').all(label::matches))
                throw ChatFailure(Problem.Server)
            return ChannelEmailAddress(local, domain)
        }
    }
}

internal suspend fun ChatClient.channelDirectory(role: UserRole): GroupDirectory {
    val groups = if (role == UserRole.Guest) permissionGroups() else groups()
    return GroupDirectory(groups.associateBy { it.id }, emptyList())
}

internal suspend fun ChatClient.canEmailChannel(info: ChannelInfo, level: Int, role: UserRole,
                                              directory: suspend () -> GroupDirectory): Boolean {
    if (level < 226 || role == UserRole.Unknown) return false
    if (level < 333) {
        val policy = info.legacyPost ?: return false
        return PostingCheck(this).issue(info.channel, Subscription(info.channel, posting = PostingRules(legacy = policy))) == null
    }
    val grant = info.post ?: return false
    return me.id in grant.users || grant.groups.isNotEmpty() && directory().allows(grant, me.id)
}

internal suspend fun ChatClient.channelEmailSenders(info: ChannelInfo, level: Int, muted: Set<Long>): List<Person> {
    val subscription = subscriptions().singleOrNull { it.channel.id == info.channel.id }
    if (subscription == null || subscription.channel != info.channel || subscription.posting != info.posting)
        throw ChatFailure(Problem.DirectoryChanged)
    val actor = myAccount()
    if (!actor.active || actor.person.id != me.id || !canEmailChannel(info, level, actor.role) { channelDirectory(actor.role) })
        throw ChatFailure(Problem.Forbidden)
    if (level < 335) return emptyList()
    // Zulip permits a bot to use its owner's posting grant and subscription. Admin access
    // to another person's bots does not qualify them as senders for this endpoint.
    val users = organizationUsers()
    if (users.distinctBy { it.person.id }.size != users.size) throw ChatFailure(Problem.Server)
    val bots = users.filter { it.role == UserRole.Bot && it.botOwner == me.id && it.active && !it.deleted &&
        !it.imported && !it.system && it.person.id > 0 && it.person.id != me.id && it.person.id !in muted }
    return listOf(actor.person) + bots.map { it.person }.orderedPeople()
}
