package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** One server registration. Keep the three kinds of targets distinct even when their IDs or labels coincide. */
class PermissionCatalog(val level: Int, val plan: Int, val organization: OrganizationRules, val settings: Change.GroupSettings,
                        val groups: List<UserGroup>, val users: List<OrganizationUser>, val channels: List<ChannelInfo>, val joined: Set<Long>)

sealed interface PermissionTarget {
    data class Organization(val rule: OrganizationRule) : PermissionTarget
    data class Stream(val channel: Channel, val rule: ChannelRule) : PermissionTarget
    data class Group(val id: Long, val name: String, val rule: GroupRule) : PermissionTarget
}

data class AssignedPermission internal constructor(val target: PermissionTarget, val current: GroupPermission,
    val direct: Boolean, val inheritedFrom: List<UserGroup>, val removal: GroupPermission?, val requiresGrant: Boolean)

fun UserGroup.canReviewPermissions() = !inactive && (!system || name != "role:nobody")

private fun GroupDirectory.parentsOf(id: Long): Set<Long> {
    val parents = mutableMapOf<Long, MutableList<Long>>()
    for (group in groups.values) if (!group.inactive) {
        for (child in group.subgroups) parents.getOrPut(child) { mutableListOf() }.add(group.id)
    }
    val queue = ArrayDeque<Long>()
    queue.add(id)
    val seen = mutableSetOf(id)
    while (queue.isNotEmpty()) for (parent in parents[queue.removeFirst()].orEmpty()) {
        if (seen.add(parent)) queue.add(parent)
    }
    return seen - id
}

class PermissionReview private constructor(val principal: UserGroup, private val catalog: PermissionCatalog,
    private val choices: PermissionChoices<OrganizationRule>, private val channels: Map<Long, ChannelInfo>) {
    val directory = choices.directory
    private val settings = catalog.settings
    private val realm = catalog.organization.grants(catalog.level, choices)
    private val nobody = directory.groups.values.singleOrNull { it.system && !it.inactive && it.name == "role:nobody" }
        ?.takeIf { it.members.isEmpty() && it.subgroups.isEmpty() }
    private val parents = directory.parentsOf(principal.id)

    val assignments = buildList<AssignedPermission> {
        fun include(target: PermissionTarget, old: GroupPermission?, options: PermissionOptions, allowed: Boolean) {
            if (old == null) return
            val direct = principal.id in old.groups
            val via = old.groups.filter { it in parents }.map(directory.groups::getValue)
            if (!direct && via.isEmpty()) return
            val last = direct && old.users.isEmpty() && old.groups.size == 1
            val next = when {
                !direct || !allowed -> null
                last -> nobody?.let { GroupPermission(emptySet(), setOf(it.id)) }
                else -> old.copy(groups = old.groups - principal.id)
            }
            val removal = next?.takeIf { options.valid(it, directory) }
            add(AssignedPermission(target, old, direct, via, removal, last && !options.nobody))
        }
        for ((rule, config) in realm.rules.options) {
            if (catalog.level < rule.level) continue
            val editable = realm.choices.editable[rule]
            include(PermissionTarget.Organization(rule), realm.rules.values[rule], editable ?: config, editable != null)
        }
        val channelChoices = PermissionChoices(directory, settings.channelRules, choices.guests, choices.muted, choices.me, choices.actor)
        for (info in channels.values.sortedBy { it.channel.name.lowercase() }) {
            val editable = channelChoices.forChannel(catalog.level, settings, info, info.channel.id in catalog.joined).editable
            for ((rule, config) in settings.channelRules) if (catalog.level >= rule.level) {
                include(PermissionTarget.Stream(info.channel, rule), info.permission(rule), config, rule in editable)
            }
        }
        val workplace = realm.rules.workplace?.groups?.flatMapTo(mutableSetOf()) { directory.closure(it) }
        for (group in directory.groups.values.sortedBy { it.name.lowercase() }) {
            if (group.system || group.inactive) continue
            val state = GroupState(directory, listOf(group.id), settings = settings)
            val allowed = group.name == group.name.trim() && state.can(GroupAction.Edit, choices.me)
            val restricted = catalog.level >= 477 && (workplace == null || group.id in workplace)
            for ((rule, config) in settings.rules) {
                val options = if (restricted && rule != GroupRule.Mention) config.adminsOnly() else config
                include(PermissionTarget.Group(group.id, group.name, rule), group.permission(rule), options ?: config, allowed && options != null)
            }
        }
    }

    internal fun matches(before: PermissionReview, row: AssignedPermission): Boolean {
        val next = row.removal ?: return false
        if (principal != before.principal || catalog.level != before.catalog.level || catalog.plan != before.catalog.plan ||
            settings != before.settings || realm.rules.waitingDays != before.realm.rules.waitingDays ||
            choices.actor != before.choices.actor || choices.me != before.choices.me ||
            row !in assignments) return false
        val target = row.target
        if (target is PermissionTarget.Organization) return realm.matches(before.realm, target.rule, next)
        if (target is PermissionTarget.Group && (directory.groups[target.id] != before.directory.groups[target.id] ||
                catalog.organization.workplace != before.catalog.organization.workplace)) return false
        if (target is PermissionTarget.Stream) {
            val id = target.channel.id
            val info = channels.getValue(id)
            val prior = before.channels.getValue(id)
            if (info.permissions != prior.permissions || info.sharedHistory != prior.sharedHistory || info.webPublic != prior.webPublic ||
                (id in catalog.joined) != (id in before.catalog.joined)) return false
        }
        return choices.sameAudience(before.choices, row.current) && choices.sameAudience(before.choices, next)
    }

    internal suspend fun write(client: ChatClient, row: AssignedPermission) {
        val next = requireNotNull(row.removal)
        when (val target = row.target) {
            is PermissionTarget.Organization -> client.setOrganizationPermission(target.rule, row.current, next)
            is PermissionTarget.Stream -> {
                val info = channels.getValue(target.channel.id)
                client.editChannel(info, info.withPermission(target.rule, next))
            }
            is PermissionTarget.Group -> {
                val group = directory.groups.getValue(target.id)
                client.saveGroup(GroupEdit(GroupAction.Edit, group, group.withPermission(target.rule, next)))
            }
        }
    }

    // A row disappearing is insufficient proof: removing a grant can also hide its target.
    internal fun readBack(target: PermissionTarget) = when (target) {
        is PermissionTarget.Organization -> realm.rules.values[target.rule]
        is PermissionTarget.Stream -> channels[target.channel.id]?.takeIf { it.channel == target.channel }?.permission(target.rule)
        is PermissionTarget.Group -> directory.groups[target.id]?.takeIf { it.name == target.name && !it.system && !it.inactive }?.permission(target.rule)
    }

    companion object {
        internal suspend fun build(catalog: PermissionCatalog, selected: UserGroup, self: Long, muted: Set<Long>): PermissionReview {
            val groups = catalog.groups.associateBy { it.id }
            val channels = catalog.channels.associateBy { it.channel.id }
            if (catalog.level < 326 || groups.size != catalog.groups.size || channels.size != catalog.channels.size ||
                groups.values.any { it.id <= 0 || it.name.isBlank() } || channels.values.any { it.channel.id <= 0 || it.channel.name.isBlank() } ||
                catalog.users.distinctBy { it.person.id }.size != catalog.users.size) throw ChatFailure(Problem.Server)
            val principal = groups[selected.id]?.takeIf { it.canReviewPermissions() && it.system == selected.system }
                ?: throw ChatFailure(Problem.DirectoryChanged)
            val choices = permissionChoices(catalog.organization.options, muted, groups, catalog.users, self)
            if (choices.actor in setOf(UserRole.Guest, UserRole.Bot, UserRole.Unknown)) throw ChatFailure(Problem.Forbidden)
            return PermissionReview(principal, catalog, choices, channels)
        }
    }
}

class AssignmentPanel internal constructor(val selected: UserGroup, val review: PermissionReview? = null, val busy: Boolean = false,
    val problem: Problem? = null, val changed: Boolean = false, val removed: PermissionTarget? = null, val unconfirmed: Boolean = false,
    val saving: Boolean = false)

class AssignedPermissions internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
    private val muted: () -> Set<Long>, private val invalidate: (PermissionTarget) -> Unit) {
    val organization get() = client.organization
    private val mutable = MutableStateFlow<AssignmentPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var revision = 0L

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (changes.any { it == Change.AccessDenied || it == Change.AccountChanged || it == Change.Disconnected }) return dismiss()
        if (changes.none { it == Change.Registered || it == Change.Groups || it == Change.Channels || it == Change.People ||
            it == Change.OrganizationPermissions || it is Change.GroupSettings || it is Change.UserPolicy ||
            it is Change.Subscriptions || it is Change.MutedUsers }) return
        revision++
        if (!panel.busy) open(panel.selected, changed = true)
    }

    private suspend fun snapshot(group: UserGroup): PermissionReview {
        do {
            val version = revision
            val hidden = muted()
            val self = client.me.id
            val catalog = client.permissionCatalog()
            val review = withContext(Dispatchers.Default) { PermissionReview.build(catalog, group, self, hidden) }
            currentCoroutineContext().ensureActive()
            if (version == revision && hidden == muted() && self == client.me.id) return review
        } while (true)
    }

    internal fun open(group: UserGroup, changed: Boolean = false) {
        val previous = mutable.value
        if (previous?.busy == true || !group.canReviewPermissions()) return
        mutable.value = AssignmentPanel(group, busy = true)
        request = scope.launch {
            try {
                val review = snapshot(group)
                // A server event for our own write can arrive after the read-back.
                val receipt = previous?.takeIf { it.selected == review.principal }?.removed?.takeIf {
                    previous?.review?.readBack(it) == review.readBack(it) }
                mutable.value = AssignmentPanel(review.principal, review, removed = receipt,
                    changed = group != review.principal || changed && (receipt == null || previous?.review?.assignments != review.assignments))
            } catch (e: ChatFailure) { ensureActive(); mutable.value = AssignmentPanel(group, problem = e.problem) }
        }
    }

    fun refresh() { mutable.value?.let { open(it.selected) } }

    fun remove(panel: AssignmentPanel, row: AssignedPermission) {
        val before = panel.review ?: return
        if (panel !== mutable.value || panel.busy || row.removal == null || before.assignments.none { it === row }) return
        val version = revision
        mutable.value = AssignmentPanel(panel.selected, busy = true, saving = true)
        request = scope.launch {
            var attempted = false
            try {
                val fresh = snapshot(panel.selected)
                if (version != revision || !fresh.matches(before, row)) {
                    mutable.value = AssignmentPanel(fresh.principal, fresh, changed = true)
                    return@launch
                }
                attempted = true
                val failure = try { fresh.write(client, row); null } catch (e: ChatFailure) { e.problem }
                finally { invalidate(row.target) }
                ensureActive()
                val after = snapshot(panel.selected)
                mutable.value = when (after.readBack(row.target)) {
                    row.removal -> AssignmentPanel(after.principal, after, removed = row.target)
                    row.current -> AssignmentPanel(after.principal, after, problem = failure ?: Problem.Server)
                    null -> AssignmentPanel(after.principal, after, unconfirmed = true)
                    else -> AssignmentPanel(after.principal, after, changed = true)
                }
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = AssignmentPanel(panel.selected, problem = e.problem, unconfirmed = attempted)
            }
        }
    }

    fun close() { if (mutable.value?.saving != true) dismiss() }

    internal fun dismiss() {
        request?.cancel()
        mutable.value = null
    }
}
