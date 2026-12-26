package chat.zurill.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class SubscriberBatch internal constructor(val source: MemberSource, val people: List<ChannelSubscriber>,
                                            internal val policy: Change.UserPolicy) {
    val limit = policy.subscriptionMessageLimit
    val automatic = policy.level < 397
    val overLimit = !automatic && limit != null && people.size > limit
    internal fun validNotification(notify: Boolean?) = when {
        automatic -> notify == null
        overLimit -> notify == false
        else -> notify != null
    }
}

data class SubscriberReceipt(val requested: Int, val confirmed: Set<Long>, val verified: Boolean, val notified: Boolean?)

/** Bulk subscription is only available from a joined channel. */
internal suspend fun canSubscribeOthers(me: Long, role: UserRole, info: ChannelInfo, policy: Change.UserPolicy,
                                       directory: suspend () -> GroupDirectory): Boolean {
    if (role == UserRole.Administrator || role == UserRole.Owner) return true
    if (role != UserRole.Member && role != UserRole.Moderator) return false
    val grants = listOfNotNull(info.permissions.administer, info.permissions.add, policy.addSubscribers)
    return grants.any { me in it.users } || grants.any { it.groups.isNotEmpty() && directory().allows(it, me) }
}

internal suspend fun ChatClient.subscribeBatch(target: ChannelInfo, batch: SubscriberBatch, notify: Boolean?,
                                               current: () -> Boolean): SubscriberReceipt {
    val ids = batch.people.mapTo(mutableSetOf()) { it.person.id }
    val channel = target.channel
    if (ids.isEmpty() || ids.size != batch.people.size || me.id in ids || !current()) throw ChatFailure(Problem.DirectoryChanged)
    var data: GroupDirectory? = null
    suspend fun directory() = data ?: GroupDirectory(groups().associateBy { it.id }, emptyList()).also { data = it }
    val role = currentRole()
    if (!canSubscribeOthers(me.id, role, target, batch.policy, ::directory)) throw ChatFailure(Problem.Forbidden)
    val source = sourceIds(batch.source, if (batch.source is MemberSource.Group) directory() else null)
    if (!source.containsAll(ids)) throw ChatFailure(Problem.DirectoryChanged)
    val rows = channelCandidates(ids).candidates
    if (batch.people.any { rows[it.person.id] != it }) throw ChatFailure(Problem.DirectoryChanged)
    val members = subscriberIds(channel.id)
    if (me.id !in members || ids.any { it in members }) throw ChatFailure(Problem.DirectoryChanged)
    // The endpoint takes a name and can create a missing channel. Check its ID and access last.
    val fresh = channelInfo(channel.id)
    currentCoroutineContext().ensureActive()
    if (!current() || fresh.channel != channel || fresh.permissions != target.permissions || fresh.webPublic != target.webPublic ||
        fresh.sharedHistory != target.sharedHistory) throw ChatFailure(Problem.DirectoryChanged)

    var failure: ChatFailure? = null
    val notified = try { subscribeMany(channel, ids, notify) } catch (e: ChatFailure) { failure = e; null }
    currentCoroutineContext().ensureActive()
    val after = try { subscriberIds(channel.id) } catch (_: ChatFailure) {
        return SubscriberReceipt(ids.size, emptySet(), verified = false, notified)
    }
    val confirmed = ids.intersect(after)
    if (confirmed.isEmpty() && failure != null) throw failure
    return SubscriberReceipt(ids.size, confirmed, verified = true, notified)
}
