package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class NewMember(val name: String, val email: String) {
    val normalized get() = NewMember(name.trim(), email.trim())
    val validEmail get() = validNewEmail(email) && email.none { it in "<>,;\"" }
    val valid get() = validFullName(name) && validEmail
    override fun toString() = "NewMember(…)"
}

data class MemberSetup internal constructor(
    val rules: AccountRules, val review: NewMember? = null, val saving: Boolean = false,
    val created: Boolean = false, val id: Long? = null, val problem: Problem? = null, val uncertain: Boolean = false,
) {
    val finished get() = created || uncertain
}

/** The server checks can_create_users on submission. It isn't exposed in the directory.
 * Keep the password out of observable state, including the review and the receipt. */
class UserCreation internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                       private val directory: () -> UsersPanel?, private val refresh: () -> Unit) {
    private val mutable = MutableStateFlow<MemberSetup?>(null)
    val state = mutable.asStateFlow()
    val origin = client.webOrigin
    private var rules = AccountRules()
    private var revision = 0L
    private var submitted = false

    internal fun apply(changes: Set<Change>) {
        val policy = changes.filterIsInstance<Change.AccountPolicy>().singleOrNull()?.rules
        val disconnected = Change.Disconnected in changes || Change.AccessDenied in changes
        if (disconnected || Change.Registered in changes || Change.AccountChanged in changes || policy != null && policy != rules) {
            revision++
            rules = when {
                disconnected -> AccountRules()
                policy != null -> policy
                Change.Registered in changes -> AccountRules()
                else -> rules
            }
            val setup = mutable.value
            if (setup != null && !submitted) mutable.value = null
        }
    }

    fun available(panel: UsersPanel) = rules.featureLevel > 0 && panel.level == rules.featureLevel &&
        panel.creator(client.me.id) != null && !panel.loading && panel.problem == null && panel.edit == null

    fun open() {
        if (mutable.value == null && available(directory() ?: return)) mutable.value = MemberSetup(rules)
    }

    fun review(input: NewMember) {
        val setup = mutable.value ?: return
        if (setup.saving || setup.finished || setup.review != null || !input.valid || !available(directory() ?: return)) return
        mutable.value = setup.copy(review = input.normalized, problem = null)
    }

    fun back() {
        val setup = mutable.value ?: return
        if (setup.saving) return
        mutable.value = if (setup.review == null || setup.finished) null else setup.copy(review = null, problem = null)
    }

    internal fun close() {
        if (mutable.value?.saving != true) mutable.value = null
    }

    fun create(reviewed: MemberSetup, password: String) {
        val input = reviewed.review ?: return
        val panel = directory() ?: return
        if (mutable.value !== reviewed || reviewed.finished || reviewed.saving || !available(panel) ||
            password.isBlank() || !rules.validPassword(password)) return
        val actor = panel.creator(client.me.id) ?: return
        val version = revision
        val pending = reviewed.copy(saving = true, problem = null)
        mutable.value = pending
        scope.launch {
            val result = try {
                val latest = client.organizationUsersById(setOf(client.me.id)).singleOrNull()
                ensureActive()
                val current = directory()
                if (mutable.value !== pending) return@launch
                if (latest != actor || current == null || !available(current) || current.creator(client.me.id) != actor || version != revision)
                    throw ChatFailure(Problem.DirectoryChanged)
                submitted = true
                val id = client.createUser(input, password)
                reviewed.copy(created = true, id = id, problem = null)
            } catch (failure: ChatFailure) {
                val uncertain = submitted && failure.problem in setOf(Problem.Network, Problem.Server)
                reviewed.copy(review = input.takeIf { uncertain }, problem = failure.problem, uncertain = uncertain)
            }
            ensureActive()
            val sent = submitted
            submitted = false
            if (mutable.value !== pending) return@launch
            mutable.value = result
            if (sent || result.problem == Problem.DirectoryChanged) refresh()
        }
    }
}
