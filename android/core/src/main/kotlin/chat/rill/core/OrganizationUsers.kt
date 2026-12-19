package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class OrganizationUser(
    val person: Person, val role: UserRole, val active: Boolean,
    val botOwner: Long? = null, val imported: Boolean = false,
)

enum class UserFilter { People, Owners, Administrators, Moderators, Members, Guests, Bots, MyBots }

data class UsersPanel(
    val users: List<OrganizationUser> = emptyList(), val loading: Boolean = false, val problem: Problem? = null,
) {
    fun matching(filter: UserFilter, inactive: Boolean, search: String, me: Long, muted: Set<Long>): List<OrganizationUser> {
        val query = search.trim()
        return users.filter { user ->
            user.active != inactive && user.person.id !in muted &&
                (user.person.name.contains(query, ignoreCase = true) || user.person.id.toString() == query.removePrefix("#")) &&
                when (filter) {
                    UserFilter.People -> user.role != UserRole.Bot
                    UserFilter.Owners -> user.role == UserRole.Owner
                    UserFilter.Administrators -> user.role == UserRole.Administrator || user.role == UserRole.Owner
                    UserFilter.Moderators -> user.role == UserRole.Moderator
                    UserFilter.Members -> user.role == UserRole.Member
                    UserFilter.Guests -> user.role == UserRole.Guest
                    UserFilter.Bots -> user.role == UserRole.Bot
                    UserFilter.MyBots -> user.role == UserRole.Bot && user.botOwner == me
                }
        }
    }
}

/** Load the larger organization directory only while it is open. */
class OrganizationUsers(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<UsersPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    fun open() {
        if (mutable.value?.loading == true) return
        mutable.value = (mutable.value ?: UsersPanel()).copy(loading = true, problem = null)
        request = scope.launch {
            do {
                stale = false
                val panel = try {
                    val rows = client.organizationUsers().sortedWith(compareBy({ it.person.name.lowercase() }, { it.person.id }))
                    UsersPanel(rows)
                } catch (error: ChatFailure) {
                    UsersPanel(problem = error.problem)
                }
                ensureActive()
                if (!stale) mutable.value = panel
            } while (stale)
        }
    }

    internal fun invalidate() {
        val panel = mutable.value ?: return
        if (panel.loading) stale = true else open()
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
