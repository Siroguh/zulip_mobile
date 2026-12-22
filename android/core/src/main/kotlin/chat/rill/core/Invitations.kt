package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** Email invitations and reusable links have independent ID sequences. */
data class InviteKey(val id: Long, val reusable: Boolean)

data class Invitation(val key: InviteKey, val email: String?, val role: UserRole, val creator: Long,
                      val created: Long, val expires: Long?, val notify: Boolean) {
    override fun toString() = "Invitation($key)"

    fun manageable(me: Long, actor: UserRole) = when {
        actor == UserRole.Owner -> true
        role == UserRole.Owner || role == UserRole.Unknown -> false
        actor == UserRole.Administrator -> true
        else -> creator == me && actor in setOf(UserRole.Member, UserRole.Moderator)
    }
}

/** Keep reusable URLs out of observable screen state, even in a backgrounded workspace. */
class InvitationList(val items: List<Invitation>, private val links: Map<InviteKey, String>) {
    fun link(key: InviteKey) = links[key]
}

interface InvitationClient {
    suspend fun invitations(): InvitationList
    suspend fun inviteOptions(): InviteOptions
    suspend fun createInviteLink(input: NewInvite): String
    suspend fun sendInvitations(input: NewInvite, notifyChoice: Boolean): InviteDelivery
    suspend fun revokeInvitation(key: InviteKey)
    suspend fun resendInvitation(id: Long)
}

enum class InviteAction { Copy, Resend, Revoke }
enum class InviteNotice { Copied, Resent, Revoked, Changed, Unconfirmed }
data class InviteReview(val item: Invitation, val action: InviteAction)
data class InvitePanel(
    val items: List<Invitation> = emptyList(), val names: Map<Long, String> = emptyMap(),
    val review: InviteReview? = null, val notice: InviteNotice? = null, val problem: Problem? = null,
    val loading: Boolean = false, val saving: Boolean = false,
) {
    val busy get() = loading || saving
}

class Invitations(private val client: ChatClient, private val scope: CoroutineScope,
                  private val now: () -> Long = { System.currentTimeMillis() / 1000 }) {
    private val mutable = MutableStateFlow<InvitePanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    val creation = InviteCreation(client, scope) { item ->
        request?.cancel()
        mutable.value = InvitePanel(review = item?.let { InviteReview(it, InviteAction.Copy) })
        open()
    }

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        creation.apply(changes)
        if (changes.none { it == Change.Invitations || it == Change.Registered || it == Change.AccountChanged || it == Change.People }) return
        if (panel.busy) stale = true else open()
    }

    fun open() = load(create = false)

    internal fun openLinkedForm() = load(create = true)

    private fun load(create: Boolean) {
        val panel = mutable.value ?: InvitePanel()
        if (panel.busy) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch {
            refresh()
            ensureActive()
            // Use the same role check as the list and the same grant lookup as the + button.
            if (create && mutable.value?.let { it.problem == null && !it.busy } == true) creation.open()
        }
    }

    private fun Invitation.current(role: UserRole) = manageable(client.me.id, role) && (expires == null || expires > now())

    private suspend fun refresh(notice: InviteNotice? = null, failure: Problem? = null) {
        do {
            stale = false
            val result = try {
                val users = client.organizationUsers()
                val role = users.singleOrNull { it.person.id == client.me.id && it.active }?.role
                if (role == null || role in setOf(UserRole.Guest, UserRole.Bot, UserRole.Unknown)) throw ChatFailure(Problem.Forbidden)
                val items = client.invitations().items.filter { it.current(role) }.sortedByDescending { it.created }
                val creators = items.mapTo(mutableSetOf()) { it.creator }
                val names = users.filter { it.person.id in creators }.associate { it.person.id to it.person.name }
                val previous = mutable.value?.review
                val review = previous?.takeIf { it.item in items && notice == null && failure == null }
                val changed = if (previous != null && previous.item !in items) InviteNotice.Changed else null
                InvitePanel(items, names, review, notice ?: changed, failure)
            } catch (error: ChatFailure) {
                InvitePanel(notice = notice, problem = error.problem)
            }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = result
        } while (stale)
    }

    fun review(item: Invitation, action: InviteAction) {
        val panel = mutable.value ?: return
        if (panel.busy || panel.review != null || item !in panel.items) return
        if (action == InviteAction.Resend && item.key.reusable || action == InviteAction.Copy && !item.key.reusable) return
        mutable.value = panel.copy(review = InviteReview(item, action), notice = null, problem = null)
    }

    fun confirm(copy: suspend (String) -> Unit) {
        val panel = mutable.value ?: return
        val (item, action) = panel.review ?: return
        if (panel.busy) return
        mutable.value = panel.copy(saving = true)
        request = scope.launch {
            var sending = false
            var problem: Problem? = null
            val notice = try {
                val role = client.currentRole()
                val fresh = client.invitations()
                ensureActive()
                when {
                    stale || !item.current(role) || item !in fresh.items -> InviteNotice.Changed
                    action == InviteAction.Copy -> {
                        val link = fresh.link(item.key) ?: throw ChatFailure(Problem.Server)
                        if (!link.startsWith("${client.webOrigin}/join/") || !link.substringAfter("/join/").matches(Regex("[A-Za-z0-9_-]+/?")))
                            throw ChatFailure(Problem.Server)
                        try { copy(link) } catch (_: Exception) { ensureActive(); throw ChatFailure(Problem.Storage) }
                        InviteNotice.Copied
                    }
                    action == InviteAction.Resend -> {
                        sending = true
                        client.resendInvitation(item.key.id)
                        InviteNotice.Resent
                    }
                    else -> {
                        client.revokeInvitation(item.key)
                        InviteNotice.Revoked
                    }
                }
            } catch (error: ChatFailure) {
                problem = error.problem
                if (sending && problem in setOf(Problem.Network, Problem.Server)) InviteNotice.Unconfirmed else null
            }
            ensureActive()
            mutable.value = panel.copy(review = null, loading = true, notice = notice)
            refresh(notice, problem)
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.saving) return
        if (panel.review != null) mutable.value = panel.copy(review = null) else close()
    }

    fun close() {
        creation.close()
        request?.cancel()
        mutable.value = null
        stale = false
    }
}
