package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class SubscriberPermissions(
    val add: GroupPermission? = null, val remove: GroupPermission? = null,
    val administer: GroupPermission? = null, val subscribe: GroupPermission? = null,
)

/** Use the same recursive grants for profile actions and channel subscriber lists. */
internal class SubscriberAuthority(private val client: ChatClient, role: UserRole) {
    private val me = client.me.id
    private val admin = role == UserRole.Owner || role == UserRole.Administrator
    val member = role == UserRole.Member || role == UserRole.Moderator || admin
    private var groups: GroupDirectory? = null

    suspend fun allows(permission: GroupPermission?, id: Long = me): Boolean {
        if (permission == null || id == me && !member) return false
        if (id in permission.users) return true
        if (permission.groups.isEmpty()) return false
        val directory = groups ?: GroupDirectory(client.groups().associateBy { it.id }, emptyList()).also { groups = it }
        return directory.allows(permission, id)
    }

    suspend fun manages(rules: SubscriberPermissions) = admin || allows(rules.administer)
    suspend fun removesAnyone(rules: SubscriberPermissions) = manages(rules) || allows(rules.remove)
    fun ownsBot(target: OrganizationUser) = target.role == UserRole.Bot && target.botOwner == me
}

data class ChannelMembership(val info: ChannelInfo, val subscribed: Boolean, val editable: Boolean = false)

data class ProfileChannelPanel(
    val person: Person, val bot: Boolean, val active: Boolean,
    val rows: List<ChannelMembership> = emptyList(), val review: ChannelMembership? = null,
    val loading: Boolean = false, val saving: Boolean = false, val changed: Boolean = false,
    val problem: Problem? = null, val failed: Problem? = null, val level: Int = 0,
    val unsupported: Boolean = false, val reviewExpired: Boolean = false,
) {
    val ready get() = !loading && !saving && !changed && !unsupported && problem == null
    val canNotify get() = review?.let { canNotifySubscriber(level, !it.subscribed) } == true
}

/** A profile exposes metadata-visible subscriptions, not necessarily access to private history. */
class ProfileSubscriptions(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<ProfileChannelPanel?>(null)
    val state = mutable.asStateFlow()
    private var policy = Change.UserPolicy(0)
    private var request: Job? = null
    private var stale = false

    internal fun apply(changes: Set<Change>) {
        val next = changes.filterIsInstance<Change.UserPolicy>().singleOrNull()
        if (next != null || Change.Registered in changes) policy = next ?: Change.UserPolicy(0)
        val panel = mutable.value ?: return
        if (next == null && Change.Registered !in changes && Change.Channels !in changes && Change.Groups !in changes &&
            Change.AccountChanged !in changes && Change.People !in changes && changes.none { it is Change.Subscriptions }) return
        if (panel.saving || panel.loading) stale = true else reload()
    }

    internal fun open(profile: Profile) {
        close()
        mutable.value = ProfileChannelPanel(profile.person, profile.role == UserRole.Bot, profile.active)
        reload()
    }

    fun reload() {
        val panel = mutable.value ?: return
        if (panel.saving || panel.loading) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch { refresh() }
    }

    private suspend fun refresh(failed: Problem? = null, attempted: ChannelMembership? = null) {
        do {
            stale = false
            val before = mutable.value ?: return
            val panel = ProfileChannelPanel(before.person, before.bot, before.active, level = policy.level)
            val result = try {
                val me = panel.person.id == client.me.id
                val supported = me || policy.level >= if (panel.bot) 458 else 440
                val channels = when {
                    me -> client.subscriptions().map { ChannelMembership(ChannelInfo(it.channel), true) }
                    supported -> client.channelMemberships(panel.person.id)
                    else -> emptyList()
                }
                val available = when {
                    me || !panel.active -> channels.filter { it.subscribed }
                    !supported -> emptyList()
                    else -> choices(panel, channels)
                }
                val rows = available.orEmpty().sortedWith(compareByDescending<ChannelMembership> { it.subscribed }
                    .thenBy { it.info.channel.name.lowercase() })
                val review = before.review?.takeIf { it in rows && before.level == panel.level }
                val applied = attempted != null && channels.any { it.info.channel.id == attempted.info.channel.id && it.subscribed != attempted.subscribed }
                panel.copy(rows = rows, changed = available == null, unsupported = !supported, review = review,
                    reviewExpired = !applied && (before.reviewExpired || before.review != null && review == null),
                    failed = failed.takeUnless { applied } ?: before.failed.takeIf { review != null })
            } catch (failure: ChatFailure) { panel.copy(problem = failure.problem) }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    internal suspend fun choices(panel: ProfileChannelPanel, channels: List<ChannelMembership>,
                                 knownUsers: List<OrganizationUser>? = null): List<ChannelMembership>? {
        val users = knownUsers ?: client.subscriptionUsers(panel.person.id)
        val target = users.singleOrNull { it.person == panel.person && it.active && !it.deleted && !it.system && !it.imported &&
            (it.role == UserRole.Bot) == panel.bot } ?: return null
        val me = client.me.id
        val actor = users.singleOrNull { it.person.id == me && it.active } ?: return null
        val authority = SubscriberAuthority(client, actor.role)
        var joined: Set<Long>? = null
        return channels.mapNotNull { row ->
            val channel = row.info.channel
            val rules = row.info.permissions
            if (row.subscribed) row.copy(editable = authority.removesAnyone(rules) || authority.ownsBot(target))
            else {
                if (!authority.member || !(authority.manages(rules) || authority.allows(policy.addSubscribers) || authority.allows(rules.add))) return@mapNotNull null
                if (channel.private && !authority.allows(rules.add) && !authority.allows(rules.subscribe)) {
                    val ids = joined ?: client.subscriptions().mapTo(mutableSetOf()) { it.channel.id }.also { joined = it }
                    if (channel.id !in ids) return@mapNotNull null
                }
                row.copy(editable = true)
            }
        }
    }

    fun review(row: ChannelMembership) {
        val panel = mutable.value ?: return
        if (panel.ready && panel.review == null && row.editable && row in panel.rows)
            mutable.value = panel.copy(review = row, failed = null, reviewExpired = false)
    }

    /** A composer suggestion and a profile review must authorize the same operation. */
    internal suspend fun change(panel: ProfileChannelPanel, row: ChannelMembership, notify: Boolean?, valid: () -> Boolean): Boolean {
        val channel = row.info.channel
        val current = client.channelInfo(channel.id)
        val subscribed = client.isSubscribed(panel.person.id, channel.id)
        val fresh = choices(panel, listOf(ChannelMembership(current, subscribed)))?.singleOrNull()
        currentCoroutineContext().ensureActive()
        if (!valid() || fresh?.editable != true || fresh.subscribed != row.subscribed || current.channel != channel ||
            current.access != row.info.access || current.sharedHistory != row.info.sharedHistory) return false
        client.subscribe(channel, !subscribed, panel.person, notify)
        return true
    }

    fun confirm(notify: Boolean?) {
        val panel = mutable.value ?: return
        val row = panel.review ?: return
        if (!panel.ready || panel.canNotify != (notify != null)) return
        mutable.value = panel.copy(saving = true, failed = null)
        request = scope.launch {
            var expired = false
            val failure = try {
                expired = !change(panel, row, notify) { !stale }
                null
            } catch (failure: ChatFailure) { failure.problem }
            ensureActive()
            // Even a lost response may have changed membership. Never repeat the write on refresh.
            mutable.value = panel.copy(loading = true, review = row.takeIf { failure != null }, failed = null, reviewExpired = expired)
            refresh(failure, row)
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.saving) return
        if (panel.review == null) close() else {
            mutable.value = panel.copy(review = null, failed = null)
            if (panel.loading) stale = true
        }
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
    }
}
