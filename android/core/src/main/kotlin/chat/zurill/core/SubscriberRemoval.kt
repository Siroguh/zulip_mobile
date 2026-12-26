package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

enum class AfterRemoval { Public, Web, Guest, Private, SeparateGrant, Unknown }

data class RemovalTarget internal constructor(
    val user: ChannelSubscriber, val access: AfterRemoval,
    internal val botOwner: Long?, internal val botRole: UserRole?, internal val actor: UserRole,
)

class SubscriberRemoval internal constructor(val people: List<RemovalTarget>, internal val policy: Change.UserPolicy) {
    val canNotify = canNotifySubscriber(policy.level, false)
    val limit = policy.subscriptionMessageLimit.takeIf { canNotify }
    val overLimit = limit != null && people.size > limit
    internal fun validNotification(notify: Boolean?) = canNotify == (notify != null) && !(overLimit && notify == true)
}

private suspend fun SubscriberAuthority.accessAfterRemoval(info: ChannelInfo, target: OrganizationUser): AfterRemoval {
    val role = if (target.role == UserRole.Bot) target.botRole else target.role
    val id = target.person.id
    return when {
        info.webPublic -> AfterRemoval.Web
        role == UserRole.Guest -> AfterRemoval.Guest
        role == null || role == UserRole.Unknown -> AfterRemoval.Unknown
        !info.channel.private -> AfterRemoval.Public
        allows(info.permissions.subscribe, id) || allows(info.permissions.add, id) -> AfterRemoval.SeparateGrant
        else -> AfterRemoval.Private
    }
}

/** Resolve the actor and every eligible target from the same directory snapshot. */
internal suspend fun ChatClient.removalTargets(info: ChannelInfo, users: Map<Long, OrganizationUser>, level: Int,
                                               muted: Set<Long>): Map<Long, RemovalTarget> {
    val actor = users[me.id]?.takeIf { it.active && !it.deleted && !it.imported && it.role != UserRole.Unknown }
        ?: return emptyMap()
    if (level < 9) return emptyMap()
    val authority = SubscriberAuthority(this, actor.role)
    val anyone = authority.removesAnyone(info.permissions)
    return buildMap {
        for ((id, user) in users) {
            if (id <= 0 || id == me.id || id in muted || !user.active || user.system || user.imported || user.deleted ||
                user.role == UserRole.Unknown || !anyone && !(level >= 145 && authority.ownsBot(user))) continue
            put(id, RemovalTarget(ChannelSubscriber(user.person, user.role), authority.accessAfterRemoval(info, user),
                user.botOwner, user.botRole, actor.role))
        }
    }
}

internal suspend fun ChatClient.subscriberAccounts(ids: Set<Long>): Map<Long, OrganizationUser> {
    val rows = if (ids.size <= 100) organizationUsersById(ids) else organizationUsers()
    val users = mutableMapOf<Long, OrganizationUser>()
    for (row in rows) if (row.person.id in ids && users.put(row.person.id, row) != null) throw ChatFailure(Problem.DirectoryChanged)
    return users
}

internal suspend fun ChatClient.removeReviewed(info: ChannelInfo, review: SubscriberRemoval, notify: Boolean?,
                                              muted: Set<Long>, current: () -> Boolean): Pair<SubscriberReceipt, Set<Long>?> {
    val ids = review.people.mapTo(mutableSetOf()) { it.user.person.id }
    val channel = info.channel
    if (ids.isEmpty() || ids.size != review.people.size || me.id in ids || !current()) throw ChatFailure(Problem.DirectoryChanged)
    val targets = removalTargets(info, subscriberAccounts(ids + me.id), review.policy.level, muted)
    if (review.people.any { targets[it.user.person.id] != it }) throw ChatFailure(Problem.DirectoryChanged)
    val before = subscriberIds(channel.id)
    if (me.id !in before || !before.containsAll(ids)) throw ChatFailure(Problem.DirectoryChanged)
    // DELETE accepts a channel name only. Check the reviewed ID, name and access immediately before sending it.
    val fresh = channelInfo(channel.id)
    currentCoroutineContext().ensureActive()
    if (!current() || fresh.channel != channel || fresh.webPublic != info.webPublic || fresh.sharedHistory != info.sharedHistory ||
        fresh.permissions != info.permissions) throw ChatFailure(Problem.DirectoryChanged)

    var failure: ChatFailure? = null
    val notified = try { unsubscribeMany(channel, ids, notify) } catch (e: ChatFailure) { failure = e; null }
    currentCoroutineContext().ensureActive()
    // removed/not_removed contain channel names, not user IDs. Read back once even after a lost response.
    val after = try { subscriberIds(channel.id).takeIf { me.id in it } } catch (_: ChatFailure) { null }
    val confirmed = if (after == null) emptySet() else ids - after
    if (after != null && confirmed.isEmpty() && failure != null) throw failure
    return SubscriberReceipt(ids.size, confirmed, after != null, notified) to after
}
