package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Match Zulip's domain validator. An address or URL is never a domain path segment. */
fun emailDomain(input: String): String? {
    val name = input.trim().lowercase()
    if (name.length !in 3..255 || '.' !in name) return null
    return name.takeIf { name.split('.').all { label ->
        label.isNotEmpty() && !label.startsWith('-') && !label.endsWith('-') &&
            label.all { it in 'a'..'z' || it in '0'..'9' || it == '-' }
    } }
}

data class AllowedDomain(val name: String, val subdomains: Boolean) {
    init { require(emailDomain(name) == name) }
}

// When the list is active Zulip ignores the disposable-address flag. Retain its value for changed-field writes.
enum class EmailRule(val listed: Boolean, val blockDisposable: Boolean) {
    AnyDomain(false, false), NoDisposable(false, true), Listed(true, false), ListedWithFallback(true, true)
}

data class JoinPolicy(val invitation: Boolean, val emails: EmailRule)

sealed interface JoinChange {
    data class Invitation(val required: Boolean) : JoinChange
    data class Emails(val before: EmailRule, val after: EmailRule) : JoinChange
    data class Add(val domain: AllowedDomain) : JoinChange
    data class Toggle(val domain: AllowedDomain) : JoinChange
    data class Remove(val domain: AllowedDomain) : JoinChange
}

data class JoiningRules(val policy: JoinPolicy, val domains: List<AllowedDomain>, val role: UserRole, val level: Int) {
    val owner get() = role == UserRole.Owner
    val editDomains get() = owner || role == UserRole.Administrator && level in 1..142

    fun after(change: JoinChange): JoiningRules? {
        return when (change) {
            is JoinChange.Invitation -> if (owner && change.required != policy.invitation)
                copy(policy = policy.copy(invitation = change.required)) else null
            is JoinChange.Emails -> if (owner && change.before == policy.emails && change.before != change.after &&
                !(change.before.listed && change.after.listed) &&
                (!change.after.listed || domains.isNotEmpty())) copy(policy = policy.copy(emails = change.after)) else null
            is JoinChange.Add -> if (editDomains && domains.none { it.name == change.domain.name })
                copy(domains = (domains + change.domain).sortedBy { it.name }) else null
            is JoinChange.Toggle -> if (editDomains && change.domain in domains)
                copy(domains = domains.map { if (it == change.domain) it.copy(subdomains = !it.subdomains) else it }) else null
            is JoinChange.Remove -> if (editDomains && change.domain in domains && (!policy.emails.listed || domains.size > 1))
                copy(domains = domains - change.domain) else null
        }
    }
}

enum class JoinNotice { Saved, Changed, Unconfirmed }
data class JoiningPanel(val rules: JoiningRules? = null, val loading: Boolean = false, val saving: Boolean = false,
                        val notice: JoinNotice? = null, val problem: Problem? = null)

class Joining internal constructor(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<JoiningPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    private suspend fun snapshot(): JoiningRules {
        val role = client.currentRole()
        if (role != UserRole.Owner && role != UserRole.Administrator) throw ChatFailure(Problem.Forbidden)
        val defaults = client.organizationDefaults()
        val policy = defaults.joining ?: throw ChatFailure(Problem.Server)
        return JoiningRules(policy, client.domains().sortedBy { it.name }, role, defaults.level)
    }

    internal fun open() {
        val panel = mutable.value
        if (panel?.loading == true || panel?.saving == true) return
        mutable.value = JoiningPanel(loading = true)
        request = scope.launch { reconcile() }
    }

    fun refresh() { if (mutable.value != null) open() }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        when {
            Change.AccountChanged in changes || Change.AccessDenied in changes || Change.Disconnected in changes -> close()
            Change.Registered in changes || Change.Joining in changes -> if (panel.loading || panel.saving) stale = true else open()
        }
    }

    fun save(reviewed: JoiningRules, change: JoinChange) {
        val panel = mutable.value ?: return
        if (panel.rules !== reviewed || panel.saving || panel.loading) return
        val expected = reviewed.after(change) ?: return
        mutable.value = JoiningPanel(reviewed, saving = true)
        request = scope.launch {
            var attempted = false
            val failure = try {
                val latest = snapshot()
                ensureActive()
                if (!stale && latest == reviewed) {
                    attempted = true
                    client.changeJoining(change)
                }
                null
            } catch (e: ChatFailure) { e.problem }
            ensureActive()
            reconcile(expected, attempted, failure)
        }
    }

    private suspend fun reconcile(expected: JoiningRules? = null, attempted: Boolean = false, failure: Problem? = null) {
        do {
            stale = false
            val result = try {
                val rules = snapshot()
                val notice = when {
                    expected == null -> null
                    !attempted -> JoinNotice.Changed
                    rules == expected -> JoinNotice.Saved
                    else -> JoinNotice.Unconfirmed
                }
                JoiningPanel(rules, notice = notice, problem = failure.takeUnless { notice == JoinNotice.Saved })
            } catch (e: ChatFailure) {
                JoiningPanel(problem = e.problem, notice = if (attempted) JoinNotice.Unconfirmed else null)
            }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
