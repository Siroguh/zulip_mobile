package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class InvitePeriod(val minutes: Int?) { Default(null), Hour(60), Day(1440), Week(10080), Month(43200), Custom(null), Never(null) }
enum class InviteWelcome { Default, None, Custom }
data class InviteChannel(val channel: Channel, val sharedHistory: Boolean)
data class InviteGroup(val id: Long, val name: String)

data class InviteOptions(
    val roles: List<UserRole>, val defaults: List<Channel>, val channels: List<InviteChannel>, val groups: List<InviteGroup>,
    val welcome: Boolean,
) {
    fun valid(input: NewInvite) = input.role in roles && input.validPeriod &&
        (!input.defaults || input.role != UserRole.Guest) && input.channels.all { it in channels } &&
        input.groups.all { it in groups } && (input.welcome == InviteWelcome.Default || welcome) &&
        (input.welcome != InviteWelcome.Custom || input.text.isNotBlank() && input.length <= 8000)
}

/** Resolve the permissions and the visible destinations from the same registration snapshot. */
fun inviteOptions(me: Long, role: UserRole, level: Int, directory: GroupDirectory, links: GroupPermission?,
                  subscribe: GroupPermission?, manageGroups: GroupPermission?, channels: List<ChannelInfo>,
                  joined: Set<Long>, defaults: Set<Long>): InviteOptions {
    fun allowed(permission: GroupPermission?) = permission != null && directory.allows(permission, me)
    val admin = role == UserRole.Owner || role == UserRole.Administrator
    val roles = buildList {
        if (role !in setOf(UserRole.Owner, UserRole.Administrator, UserRole.Moderator, UserRole.Member) ||
            level < 261 || !allowed(links)) return@buildList
        add(UserRole.Member)
        add(UserRole.Guest)
        if (admin) {
            add(UserRole.Moderator)
            add(UserRole.Administrator)
            if (role == UserRole.Owner) add(UserRole.Owner)
        }
    }
    val manageAll = allowed(manageGroups)
    val groups = directory.groups.values.filter { group ->
        level >= 322 && !group.inactive && !group.system && (manageAll || allowed(group.permissions.manage) || allowed(group.permissions.add))
    }.map { InviteGroup(it.id, it.name) }.sortedBy { it.name.lowercase() }
    val canAdd = admin || allowed(subscribe)
    val available = channels.distinctBy { it.channel.id }.sortedBy { it.channel.name.lowercase() }
    val choices = available.filter { info ->
        val rules = info.permissions
        val add = allowed(rules.add)
        val content = !info.channel.private || info.channel.id in joined || add || allowed(rules.subscribe)
        content && (canAdd || add || allowed(rules.administer) || level >= 342 && info.channel.id in defaults)
    }.map { InviteChannel(it.channel, it.sharedHistory) }
    return InviteOptions(roles, available.map { it.channel }.filter { it.id in defaults }, choices, groups, admin && level >= 416)
}

data class NewInvite(
    val role: UserRole = UserRole.Member, val period: InvitePeriod = InvitePeriod.Week, val customMinutes: String = "",
    val defaults: Boolean = true, val channels: Set<InviteChannel> = emptySet(), val groups: Set<InviteGroup> = emptySet(),
    val welcome: InviteWelcome = InviteWelcome.Default, val text: String = "",
) {
    val minutes get() = if (period == InvitePeriod.Custom) customMinutes.toIntOrNull() else period.minutes
    val validPeriod get() = period != InvitePeriod.Custom || (minutes ?: 0) > 0
    val length get() = text.codePointCount(0, text.length)
    val message get() = when (welcome) {
        InviteWelcome.Default -> null
        InviteWelcome.None -> ""
        InviteWelcome.Custom -> text.trim()
    }
    override fun toString() = "NewInvite(role=$role)"
}

data class InviteSetup(val options: InviteOptions? = null, val input: NewInvite = NewInvite(), val reviewing: Boolean = false,
                       val loading: Boolean = false, val saving: Boolean = false, val changed: Boolean = false,
                       val problem: Problem? = null, val created: Invitation? = null, val uncertain: Boolean = false) {
    val ready get() = !loading && !saving && !uncertain && created == null && options?.valid(input) == true
}

class InviteCreation internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                          private val finished: (Invitation?) -> Unit) {
    private val mutable = MutableStateFlow<InviteSetup?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (changes.none { it == Change.Registered || it == Change.AccountChanged || it == Change.Groups ||
                it == Change.Channels || it == Change.DefaultChannels || it == Change.InvitePermissions ||
                it is Change.UserPolicy || it is Change.GroupSettings }) return
        if (panel.saving) stale = true else open()
    }

    fun open() {
        val panel = mutable.value ?: InviteSetup()
        if (panel.saving || panel.created != null || panel.uncertain) return
        request?.cancel()
        mutable.value = panel.copy(loading = true, problem = null, reviewing = false)
        request = scope.launch {
            val updated = try {
                val options = client.inviteOptions()
                panel.copy(options = options, changed = panel.options != null && panel.options != options, problem = null)
            } catch (failure: ChatFailure) { panel.copy(options = null, problem = failure.problem) }
            ensureActive()
            mutable.value = updated.copy(loading = false, reviewing = false)
        }
    }

    fun edit(input: NewInvite) {
        val panel = mutable.value ?: return
        if (!panel.saving && !panel.loading && !panel.reviewing && !panel.uncertain && panel.created == null)
            mutable.value = panel.copy(input = input, changed = false, problem = null)
    }

    fun review() {
        val panel = mutable.value ?: return
        if (panel.ready) mutable.value = panel.copy(reviewing = true, changed = false, problem = null)
    }

    fun submit() {
        val panel = mutable.value ?: return
        if (!panel.ready || !panel.reviewing) return
        stale = false
        mutable.value = panel.copy(saving = true)
        request = scope.launch {
            var attempted = false
            val result = try {
                val fresh = client.inviteOptions()
                ensureActive()
                if (stale || !fresh.valid(panel.input) || panel.input.defaults && panel.options?.defaults != fresh.defaults) {
                    panel.copy(options = fresh, changed = true)
                } else {
                    attempted = true
                    val url = client.createInviteLink(panel.input)
                    val pending = client.invitations()
                    val link = pending.items.singleOrNull { it.key.reusable && it.creator == client.me.id &&
                        it.role == panel.input.role && pending.link(it.key) == url }
                    InviteSetup(created = link, uncertain = link == null)
                }
            } catch (failure: ChatFailure) {
                panel.copy(problem = failure.problem, uncertain = attempted && failure.problem in setOf(Problem.Network, Problem.Server))
            }
            ensureActive()
            mutable.value = result.copy(reviewing = false)
        }
    }

    fun viewLink() {
        val item = mutable.value?.created ?: return
        close()
        finished(item)
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.saving) return
        if (panel.reviewing) mutable.value = panel.copy(reviewing = false) else {
            close()
            if (panel.created != null || panel.uncertain) finished(null)
        }
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
    }
}
