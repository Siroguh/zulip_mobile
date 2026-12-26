package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class NewBot(val name: String = "", val username: String = "", val kind: BotKind = BotKind.Incoming,
                  val url: String = "", val format: WebhookFormat = WebhookFormat.Zulip) {
    val normalized get() = copy(name = name.trim(), username = username.trim(), url = if (kind == BotKind.Outgoing) url.trim() else "")
    val webhook get() = WebhookConfig(url, format)
    val valid get() = validFullName(name) && validBotUsername(username.trim()) && when (kind) {
        BotKind.Generic, BotKind.Incoming -> true
        BotKind.Outgoing -> webhook.valid
        else -> false
    }
    fun email(domain: String) = "${username.trim()}-bot@$domain"
    override fun toString() = "NewBot(kind=$kind)"
}

data class BotSetup(val domain: String, val input: NewBot = NewBot(), val kinds: List<BotKind> = emptyList(),
                    val loading: Boolean = false, val saving: Boolean = false, val problem: Problem? = null,
                    val failed: Problem? = null, val created: Long? = null) {
    fun nameUsed(rows: List<OrganizationUser>): Boolean {
        val name = input.name.trim()
        return rows.any { it.active && it.person.name == name }
    }
    fun emailUsed(rows: List<OrganizationUser>): Boolean {
        val email = input.email(domain)
        return rows.any { it.botEmail.equals(email, true) }
    }
    fun ready(panel: UsersPanel) = !loading && !saving && !panel.loading && panel.problem == null && problem == null &&
        created == null && input.kind in kinds && domain == panel.botDomain && input.valid && !nameUsed(panel.users) && !emailUsed(panel.users)
}

/** Creation permissions depend on live group membership; resolve only while the form is open. */
class BotCreation internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                       private val directory: () -> UsersPanel?, private val refresh: () -> Unit) {
    private val mutable = MutableStateFlow<BotSetup?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var policy = BotPolicy()

    internal fun configure(value: BotPolicy) {
        policy = value
        reload()
    }

    fun open() {
        val panel = directory() ?: return
        val domain = panel.botDomain ?: return
        if (mutable.value != null || panel.edit != null || panel.loading || !panel.canAddBot(client.me.id)) return
        mutable.value = BotSetup(domain)
        reload()
    }

    fun reload() {
        val state = mutable.value ?: return
        if (state.saving || state.created != null) return
        request?.cancel()
        val panel = directory() ?: return
        val actor = panel.users.firstOrNull { it.person.id == client.me.id }
        val pending = state.copy(loading = true, problem = null)
        mutable.value = pending
        if (panel.loading) return
        request = scope.launch {
            val result = try {
                val options = if (actor == null || state.domain != policy.domain) emptyList() else policy.creationKinds(actor, client::groups)
                pending.copy(loading = false, kinds = options)
            } catch (failure: ChatFailure) {
                pending.copy(loading = false, problem = failure.problem)
            }
            ensureActive()
            mutable.value = result
        }
    }

    fun edit(input: NewBot) {
        val state = mutable.value ?: return
        if (state.saving || state.loading || state.created != null) return
        mutable.value = state.copy(input = input, failed = null)
    }

    fun create() {
        val state = mutable.value ?: return
        if (!state.ready(directory() ?: return)) return
        mutable.value = state.copy(saving = true, failed = null)
        request = scope.launch {
            val result = try {
                val reviewed = policy
                val index = client.organizationUsers().orderedIndex()
                val actor = index.byId[client.me.id] ?: throw ChatFailure(Problem.DirectoryChanged)
                val allowed = reviewed.permits(actor, state.input.kind, client::groups)
                ensureActive()
                if (!allowed || reviewed != policy || directory()?.loading != false ||
                    !state.ready(UsersPanel(index, botDomain = reviewed.domain))) throw ChatFailure(Problem.DirectoryChanged)
                val id = client.createBot(state.input.normalized)
                state.copy(created = id, failed = null, input = state.input.copy(url = ""))
            } catch (failure: ChatFailure) {
                state.copy(failed = failure.problem)
            }
            ensureActive()
            mutable.value = result
            refresh()
        }
    }

    fun close() {
        if (mutable.value?.saving == true) return
        request?.cancel()
        mutable.value = null
    }
}
