package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class OrganizationRule(val level: Int = 326, val ownerOnly: Boolean = false) {
    PublicChannel, PrivateChannel, WebChannel, AddSubscribers(341), TopicPolicy(392), DeletePolicy(407),
    StartDirect, Direct, MentionMany(352), MoveWithin, MoveAcross, Resolve(367), DeleteOwn, DeleteAny, Summarize(350),
    Invite(ownerOnly = true), InviteLink(ownerOnly = true), Directory, CreateGroups(ownerOnly = true),
    ManageGroups(ownerOnly = true), Emoji, Bots(344), IncomingBots(344), Billing(363, ownerOnly = true),
}

data class OrganizationRules(
    val values: Map<OrganizationRule, GroupPermission>, val options: Map<OrganizationRule, PermissionOptions>,
    val planLocked: Set<OrganizationRule> = emptySet(), val workplace: GroupPermission? = null,
)

data class OrganizationGrants(val rules: OrganizationRules, val choices: PermissionChoices<OrganizationRule>, val level: Int) {
    fun valid(rule: OrganizationRule, value: GroupPermission): Boolean {
        val old = rules.values[rule] ?: return false
        return choices.valid(rule, value, old)
    }

    internal fun matches(reviewed: OrganizationGrants, rule: OrganizationRule, value: GroupPermission): Boolean {
        val old = rules.values[rule] ?: return false
        return level == reviewed.level && old == reviewed.rules.values[rule] && valid(rule, value) &&
            choices.sameAudience(reviewed.choices, rule, old) && choices.sameAudience(reviewed.choices, rule, value)
    }
}

suspend fun ChatClient.organizationGrants(muted: Set<Long>): OrganizationGrants {
    val snapshot = organizationDefaults()
    val rules = snapshot.permissions ?: throw ChatFailure(Problem.Forbidden)
    val choices = permissionChoices(rules.options, muted)
    val owner = choices.actor == UserRole.Owner
    if (!owner && choices.actor != UserRole.Administrator) throw ChatFailure(Problem.Forbidden)
    val options = rules.options.filterKeys { rule ->
        rule in rules.values && snapshot.level >= rule.level && rule !in rules.planLocked && (owner || !rule.ownerOnly)
    }.toMutableMap()
    // Managing a group used to classify workplace users can affect billing.
    val manage = OrganizationRule.ManageGroups
    if (snapshot.level >= 477 && rules.workplace?.groups?.all { choices.directory.groups[it]?.system == true } != true) {
        options[manage]?.let { config ->
            val roles = setOf("role:owners", "role:administrators", "role:nobody").filterTo(mutableSetOf()) {
                config.roles.isEmpty() || it in config.roles
            }
            if (roles.isEmpty()) options.remove(manage) else options[manage] = config.copy(systemOnly = true, roles = roles)
        }
    }
    return OrganizationGrants(rules, choices.copy(editable = options), snapshot.level)
}

// Every refresh replaces the review target, even when the displayed names are unchanged.
class OrganizationPermissionPanel(val grants: OrganizationGrants? = null, val busy: Boolean = false,
                                  val problem: Problem? = null, val changed: Boolean = false, val saved: OrganizationRule? = null,
                                  val unconfirmed: Boolean = false)

class OrganizationPermissions(private val client: ChatClient, private val scope: CoroutineScope, private val muted: () -> Set<Long>) {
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
        if (changes.none { it == Change.Registered || it == Change.OrganizationPermissions ||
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
                mutable.value = OrganizationPermissionPanel(latest, changed = changed, saved = previous?.saved.takeUnless { changed })
            } catch (e: ChatFailure) { ensureActive(); mutable.value = OrganizationPermissionPanel(problem = e.problem) }
        }
    }

    fun refresh() { if (mutable.value != null) open() }

    private suspend fun snapshot(): OrganizationGrants {
        do {
            stale = false
            val current = client.organizationGrants(muted())
            currentCoroutineContext().ensureActive()
            if (!stale && current.choices.muted == muted()) return current
        } while (true)
    }

    fun save(reviewed: OrganizationPermissionPanel, rule: OrganizationRule, value: GroupPermission) {
        val before = reviewed.grants ?: return
        if (reviewed !== mutable.value || reviewed.busy || !before.valid(rule, value)) return
        writing = true
        mutable.value = OrganizationPermissionPanel(before, busy = true)
        request = scope.launch {
            var attempted = false
            try {
                val fresh = snapshot()
                if (!fresh.matches(before, rule, value)) {
                    mutable.value = OrganizationPermissionPanel(fresh, changed = true)
                    return@launch
                }
                val old = fresh.rules.values.getValue(rule)
                attempted = true
                val failure = try { client.setOrganizationPermission(rule, old, value); null } catch (e: ChatFailure) { e.problem }
                ensureActive()
                val after = snapshot()
                mutable.value = when (after.rules.values[rule]) {
                    value -> OrganizationPermissionPanel(after, saved = rule)
                    old -> OrganizationPermissionPanel(after, problem = failure ?: Problem.Server)
                    else -> OrganizationPermissionPanel(after, changed = true)
                }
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
