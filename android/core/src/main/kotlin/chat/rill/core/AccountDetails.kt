package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

interface AccountClient {
    suspend fun myAccount(): Profile
    suspend fun changeName(name: String): Profile
    suspend fun requestEmail(email: String)
    suspend fun changePassword(current: String, replacement: String)
}

enum class AccountField { Name, Email, Password }

data class AccountRules(
    val nameRestricted: Boolean? = null, val emailRestricted: Boolean? = null,
    val password: Boolean = false, val minimum: Int = 1, val maximum: Int? = null,
    val version: String? = null, val featureLevel: Int = 0,
) {
    fun allows(profile: Profile?, field: AccountField): Boolean {
        if (profile == null || !profile.active || profile.role == UserRole.Bot) return false
        val admin = profile.role == UserRole.Owner || profile.role == UserRole.Administrator
        return when (field) {
            AccountField.Name -> nameRestricted != null && (!nameRestricted || admin)
            AccountField.Email -> emailRestricted != null && (!emailRestricted || admin) && profile.email != null
            AccountField.Password -> password
        }
    }

    fun validPassword(value: String) = value.codePointCount(0, value.length) in minimum.coerceAtLeast(1)..(maximum ?: Int.MAX_VALUE)
}

private val forbiddenSuffix = Regex("\\|\\p{Nd}+$")
fun validFullName(input: String): Boolean {
    val name = input.trim()
    return name.codePointCount(0, name.length) in 1..100 && !forbiddenSuffix.containsMatchIn(name) &&
        name.none { it in "*`\\>\"@" } && name.codePoints().noneMatch { code ->
            code != 32 && when (Character.getType(code).toByte()) {
                Character.CONTROL, Character.FORMAT, Character.SURROGATE, Character.UNASSIGNED, Character.PRIVATE_USE,
                Character.LINE_SEPARATOR, Character.PARAGRAPH_SEPARATOR, Character.SPACE_SEPARATOR -> true
                else -> false
            }
        }
}

fun validNewEmail(input: String): Boolean {
    val email = input.trim()
    return email.count { it == '@' } == 1 && !email.startsWith('@') && !email.endsWith('@') &&
        email.none { it.isWhitespace() || it.isISOControl() || it == ':' }
}

data class AccountPanel(
    val profile: Profile? = null, val field: AccountField? = null,
    val busy: Boolean = false, val problem: Problem? = null, val completed: AccountField? = null,
)

/** Passwords never enter state. Email requests leave the verified address in place until confirmation. */
class AccountDetails(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<AccountPanel?>(null)
    val panel = mutable.asStateFlow()
    private val limits = MutableStateFlow(AccountRules())
    val rules = limits.asStateFlow()
    private val display = MutableStateFlow(client.me.name)
    val name = display.asStateFlow()
    private var request: Job? = null
    private var stale = false

    internal fun apply(changes: Set<Change>) {
        val policy = changes.filterIsInstance<Change.AccountPolicy>().singleOrNull()
        if (policy != null || Change.Registered in changes) limits.value = policy?.rules ?: AccountRules()
        changes.filterIsInstance<Change.OwnName>().singleOrNull()?.let { display.value = it.name }
        if (mutable.value != null && (Change.Registered in changes || Change.AccountChanged in changes)) {
            if (mutable.value?.busy == true) stale = true else refresh()
        }
    }

    fun open() {
        if (mutable.value?.busy == true) return
        mutable.value = AccountPanel()
        refresh()
    }

    private fun refresh() {
        val panel = mutable.value ?: return
        run(panel) { panel.copy(profile = client.myAccount(), problem = null) }
    }

    fun back() {
        val current = mutable.value ?: return
        if (current.field == null) close()
        else if (!current.busy) mutable.value = AccountPanel(current.profile)
    }

    internal fun close() {
        request?.cancel()
        mutable.value = null
        stale = false
    }

    fun edit(field: AccountField) {
        val current = mutable.value ?: return
        if (!current.busy && current.field == null && limits.value.allows(current.profile, field)) {
            mutable.value = AccountPanel(current.profile, field)
        }
    }

    fun saveName(input: String) {
        val name = input.trim()
        save(AccountField.Name) { profile ->
            if (!validFullName(name) || name == profile.person.name) return@save null
            val updated = client.changeName(name)
            // Restricted name changes can be silently ignored even on HTTP 200.
            if (updated.person.name != name) throw ChatFailure(Problem.Forbidden)
            updated
        }
    }

    fun requestEmail(input: String) {
        val email = input.trim()
        save(AccountField.Email) { profile ->
            if (!validNewEmail(email) || email.equals(profile.email, true)) return@save null
            client.requestEmail(email)
            profile
        }
    }

    fun savePassword(current: String, replacement: String) {
        if (current.isEmpty() || replacement == current || !limits.value.validPassword(replacement)) return
        save(AccountField.Password) { profile ->
            client.changePassword(current, replacement)
            profile
        }
    }

    private fun save(field: AccountField, change: suspend (Profile) -> Profile?) {
        val panel = mutable.value ?: return
        val profile = panel.profile ?: return
        if (panel.field != field || panel.busy || !limits.value.allows(profile, field)) return
        run(panel) {
            val updated = change(profile) ?: return@run panel
            AccountPanel(updated, completed = field)
        }
    }

    private fun run(before: AccountPanel, operation: suspend () -> AccountPanel) {
        mutable.value = before.copy(busy = true, problem = null)
        request = scope.launch {
            val next = try {
                operation().also { if (it.profile?.person?.id != client.me.id) throw ChatFailure(Problem.Server) }
            } catch (e: ChatFailure) {
                before.copy(problem = e.problem)
            }
            ensureActive()
            mutable.value = next
            if (stale) {
                stale = false
                refresh()
            } else if (next.problem == null) next.profile?.let { display.value = it.person.name }
        }
    }
}
