package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class OrganizationRule(val level: Int = 326, val ownerOnly: Boolean = false) {
    PublicChannel, PrivateChannel, WebChannel, AddSubscribers(341), TopicPolicy(392), DeletePolicy(407),
    StartDirect, Direct, MentionMany(352), MoveWithin, MoveAcross, Resolve(367), DeleteOwn, DeleteAny, Summarize(350),
    Invite(ownerOnly = true), InviteLink(ownerOnly = true), Directory, CreateGroups(ownerOnly = true),
    ManageGroups(ownerOnly = true), Emoji, Bots(344), IncomingBots(344), Billing(363, ownerOnly = true),
}

data class WebAccess(val enabled: Boolean, val plan: Int)
data class WebPublicChannel(val id: Long, val name: String, val archived: Boolean)

data class OrganizationRules(
    val values: Map<OrganizationRule, GroupPermission>, val options: Map<OrganizationRule, PermissionOptions>,
    val planLocked: Set<OrganizationRule> = emptySet(), val workplace: GroupPermission? = null,
    val waitingDays: Int? = null, val webAccess: WebAccess? = null,
    val guests: Map<GuestSetting, Boolean> = emptyMap(),
)

data class OrganizationGrants(val rules: OrganizationRules, val choices: PermissionChoices<OrganizationRule>, val level: Int,
                              val webChannels: List<WebPublicChannel>? = null) {
    val waitingDays get() = rules.waitingDays?.takeIf { it >= 0 && choices.actor == UserRole.Owner }
    val workplace by lazy { WorkplaceMembership(this) }

    fun valid(rule: OrganizationRule, value: GroupPermission): Boolean {
        val old = rules.values[rule] ?: return false
        return choices.valid(rule, value, old)
    }

    internal fun matches(reviewed: OrganizationGrants, rule: OrganizationRule, value: GroupPermission): Boolean {
        val old = rules.values[rule] ?: return false
        return level == reviewed.level && rules.waitingDays == reviewed.rules.waitingDays && old == reviewed.rules.values[rule] && valid(rule, value) &&
            choices.sameAudience(reviewed.choices, rule, old) && choices.sameAudience(reviewed.choices, rule, value)
    }
}

suspend fun ChatClient.organizationGrants(muted: Set<Long>): OrganizationGrants {
    val snapshot = organizationDefaults()
    val rules = snapshot.permissions ?: throw ChatFailure(Problem.Forbidden)
    val choices = permissionChoices(rules.options, muted)
    if (choices.actor != UserRole.Owner && choices.actor != UserRole.Administrator) throw ChatFailure(Problem.Forbidden)
    return rules.grants(snapshot.level, choices)
}

internal fun OrganizationRules.grants(level: Int, choices: PermissionChoices<OrganizationRule>): OrganizationGrants {
    val rules = this
    val owner = choices.actor == UserRole.Owner
    val admin = owner || choices.actor == UserRole.Administrator
    val options = rules.options.filterKeys { rule ->
        admin && rule in rules.values && level >= rule.level && rule !in rules.planLocked && (owner || !rule.ownerOnly) &&
            (rule != OrganizationRule.WebChannel || rules.webAccess?.enabled == true)
    }.toMutableMap()
    // At zero days the roles are equivalent. Keep an existing full-members grant editable.
    if (rules.waitingDays == 0) {
        val full = choices.directory.groups.values.singleOrNull { it.system && it.name == "role:fullmembers" }
        if (full != null) options.replaceAll { rule, option ->
            option.copy(allowFullMembers = full.id in rules.values.getValue(rule).groups)
        }
    }
    // Managing a group used to classify workplace users can affect billing.
    val manage = OrganizationRule.ManageGroups
    if (level >= 477 && rules.workplace?.groups?.all { choices.directory.groups[it]?.system == true } != true) {
        val restricted = options[manage]?.adminsOnly()
        if (restricted == null) options.remove(manage) else options[manage] = restricted
    }
    return OrganizationGrants(rules, choices.copy(editable = options), level)
}

internal fun PermissionOptions.adminsOnly(): PermissionOptions? {
    val allowed = setOf("role:owners", "role:administrators", "role:nobody").filterTo(mutableSetOf()) {
        roles.isEmpty() || it in roles
    }
    return if (allowed.isEmpty()) null else copy(systemOnly = true, roles = allowed)
}

// Every refresh replaces the review target, even when the displayed names are unchanged.
class OrganizationPermissionPanel(val grants: OrganizationGrants? = null, val busy: Boolean = false,
                                  val problem: Problem? = null, val changed: Boolean = false, val saved: OrganizationRule? = null,
                                  val unconfirmed: Boolean = false, val waitingSaved: Boolean = false,
                                  val loadingWeb: Boolean = false, val webSaved: Boolean = false, val guestSaved: GuestSetting? = null,
                                  val workplaceSaved: Boolean = false)

class OrganizationPermissions(private val client: ChatClient, private val scope: CoroutineScope,
                              private val groupsChanged: () -> Unit = {}, private val muted: () -> Set<Long>) {
    private val mutable = MutableStateFlow<OrganizationPermissionPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var writing = false

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (Change.AccountChanged in changes || Change.AccessDenied in changes || Change.Disconnected in changes) {
            dismiss()
            return
        }
        val web = panel.loadingWeb || panel.grants?.webChannels != null
        if (changes.none { it == Change.Registered || it == Change.OrganizationPermissions || web && it == Change.Channels ||
                it == Change.Groups || it == Change.People || it is Change.MutedUsers }) return
        if (panel.busy) stale = true else open()
    }

    internal fun open() {
        val previous = mutable.value
        if (previous?.busy == true) return
        mutable.value = OrganizationPermissionPanel(previous?.grants, busy = true)
        request = scope.launch {
            try {
                val latest = snapshot()
                val changed = previous?.grants != null && previous.grants != latest
                mutable.value = OrganizationPermissionPanel(latest, changed = changed, saved = previous?.saved.takeUnless { changed },
                    waitingSaved = !changed && previous?.waitingSaved == true, webSaved = !changed && previous?.webSaved == true,
                    guestSaved = previous?.guestSaved.takeUnless { changed }, workplaceSaved = !changed && previous?.workplaceSaved == true)
            } catch (e: ChatFailure) { ensureActive(); mutable.value = OrganizationPermissionPanel(problem = e.problem) }
        }
    }

    fun refresh() { if (mutable.value != null) open() }

    private suspend fun snapshot(reviewWeb: Boolean = false): OrganizationGrants {
        do {
            stale = false
            val grants = client.organizationGrants(muted())
            val current = if (reviewWeb && grants.rules.webAccess != null) grants.copy(webChannels = channels()) else grants
            currentCoroutineContext().ensureActive()
            if (!stale && current.choices.muted == muted()) return current
        } while (true)
    }

    private suspend fun channels(): List<WebPublicChannel> {
        val rows = client.webPublicChannels()
        val ids = mutableSetOf<Long>()
        if (rows.any { it.id <= 0 || it.name.isBlank() || !ids.add(it.id) }) throw ChatFailure(Problem.Server)
        return rows.sortedWith(compareBy<WebPublicChannel> { it.archived }.thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
    }

    fun reviewWebAccess() {
        val panel = mutable.value ?: return
        val before = panel.grants ?: return
        if (panel.busy || before.rules.webAccess == null || before.webChannels != null) return
        mutable.value = OrganizationPermissionPanel(before, busy = true, loadingWeb = true)
        request = scope.launch {
            try {
                val rows = channels()
                ensureActive()
                mutable.value = OrganizationPermissionPanel(before.copy(webChannels = rows))
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = OrganizationPermissionPanel(before, problem = e.problem)
            }
            if (stale) open()
        }
    }

    fun cancelWebAccess() {
        val panel = mutable.value ?: return
        val grants = panel.grants ?: return
        if (writing || !panel.loadingWeb && grants.webChannels == null) return
        request?.cancel()
        mutable.value = OrganizationPermissionPanel(grants.copy(webChannels = null))
        if (stale) open()
    }

    fun saveWebAccess(reviewed: OrganizationPermissionPanel) {
        val before = reviewed.grants ?: return
        val enabled = before.rules.webAccess?.enabled ?: return
        val creators = before.rules.values[OrganizationRule.WebChannel] ?: return
        if (before.webChannels == null) return
        change(reviewed, allowed = { fresh ->
            fresh.level == before.level && fresh.rules == before.rules && fresh.webChannels == before.webChannels &&
                fresh.choices.sameAudience(before.choices, OrganizationRule.WebChannel, creators)
        }, write = { client.setWebAccess(!enabled) }) { after, failure ->
            when (after.rules.webAccess?.enabled) {
                !enabled -> OrganizationPermissionPanel(after, webSaved = true)
                enabled -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                else -> OrganizationPermissionPanel(after, changed = true)
            }
        }
    }

    fun save(reviewed: OrganizationPermissionPanel, rule: OrganizationRule, value: GroupPermission) {
        val before = reviewed.grants ?: return
        if (!before.valid(rule, value)) return
        val old = before.rules.values[rule] ?: return
        change(reviewed, allowed = { it.matches(before, rule, value) }, write = { client.setOrganizationPermission(rule, old, value) }) { after, failure ->
            when (after.rules.values[rule]) {
                value -> OrganizationPermissionPanel(after, saved = rule)
                old -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                else -> OrganizationPermissionPanel(after, changed = true)
            }
        }
    }

    fun toggleGuestSetting(reviewed: OrganizationPermissionPanel, setting: GuestSetting) {
        val before = reviewed.grants ?: return
        val old = before.rules.guests[setting] ?: return
        if (before.level < setting.level) return
        change(reviewed, allowed = { it.level == before.level && it.choices.actor == before.choices.actor && it.rules.guests == before.rules.guests },
            write = { client.setGuestSetting(setting, !old) }) { after, failure ->
            when (after.rules.guests[setting]) {
                !old -> OrganizationPermissionPanel(after, guestSaved = setting)
                old -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                else -> OrganizationPermissionPanel(after, changed = true)
            }
        }
    }

    fun saveWorkplaceMember(reviewed: OrganizationPermissionPanel, edit: WorkplaceChange) {
        val before = reviewed.grants ?: return
        if (before.workplace.review(edit.group, edit.person) != edit) return
        val updated = edit.updated
        change(reviewed, allowed = { it.workplace.matches(before, edit) }, write = {
            try { client.saveGroup(GroupEdit(GroupAction.Members, edit.group, updated)) }
            finally { groupsChanged() }
        }) { after, failure ->
            when {
                after.rules.workplace != before.rules.workplace -> OrganizationPermissionPanel(after, changed = true)
                updated in after.workplace.groups -> OrganizationPermissionPanel(after, workplaceSaved = true)
                edit.group in after.workplace.groups -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                else -> OrganizationPermissionPanel(after, changed = true)
            }
        }
    }

    fun saveWaitingPeriod(reviewed: OrganizationPermissionPanel, days: Int) {
        val before = reviewed.grants ?: return
        val old = before.waitingDays ?: return
        if (days < 0 || days == old) return
        change(reviewed, allowed = { it.level == before.level && it.waitingDays == old && it.rules == before.rules },
            write = { client.setWaitingPeriod(days) }) { after, failure ->
            when (after.waitingDays) {
                days -> OrganizationPermissionPanel(after, waitingSaved = true)
                old -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                else -> OrganizationPermissionPanel(after, changed = true)
            }
        }
    }

    private fun change(reviewed: OrganizationPermissionPanel, allowed: (OrganizationGrants) -> Boolean, write: suspend () -> Unit,
                       reconcile: (OrganizationGrants, Problem?) -> OrganizationPermissionPanel) {
        val before = reviewed.grants ?: return
        if (reviewed !== mutable.value || reviewed.busy) return
        writing = true
        mutable.value = OrganizationPermissionPanel(before, busy = true)
        request = scope.launch {
            var attempted = false
            try {
                val fresh = snapshot(reviewWeb = before.webChannels != null)
                if (!allowed(fresh)) {
                    mutable.value = OrganizationPermissionPanel(fresh.copy(webChannels = null), changed = true)
                    return@launch
                }
                attempted = true
                val failure = try { write(); null } catch (e: ChatFailure) { e.problem }
                ensureActive()
                mutable.value = reconcile(snapshot(), failure)
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = OrganizationPermissionPanel(problem = e.problem, unconfirmed = attempted)
            }
            finally { if (isActive) writing = false }
        }
    }

    fun close() {
        if (!writing) dismiss()
    }

    internal fun dismiss() {
        request?.cancel()
        writing = false
        mutable.value = null
    }
}
