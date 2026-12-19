package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class OrganizationUser(
    val person: Person, val role: UserRole, val active: Boolean,
    val botOwner: Long? = null, val imported: Boolean = false,
)

enum class UserFilter { People, Owners, Administrators, Moderators, Members, Guests, Bots, MyBots }

enum class UserAction { Rename, ChangeRole }

sealed interface UserMutation {
    data class Rename(val name: String) : UserMutation
    data class ChangeRole(val role: UserRole) : UserMutation
}

data class UserEdit(val target: OrganizationUser, val action: UserAction, val saving: Boolean = false, val problem: Problem? = null)

data class UsersPanel(
    val users: List<OrganizationUser> = emptyList(), val loading: Boolean = false, val problem: Problem? = null,
    val edit: UserEdit? = null,
) {
    private val byId = users.associateBy { it.person.id }
    private val ownerCount = users.count { it.active && it.role == UserRole.Owner }

    private fun manager(me: Long, target: OrganizationUser): UserRole? {
        if (byId[target.person.id] != target || target.role == UserRole.Bot || target.role == UserRole.Unknown) return null
        return byId[me]?.takeIf { it.active && (it.role == UserRole.Owner || it.role == UserRole.Administrator) }?.role
    }

    fun roles(me: Long, target: OrganizationUser): List<UserRole> {
        val actor = manager(me, target) ?: return emptyList()
        if (target.role == UserRole.Owner && (actor != UserRole.Owner || target.active && ownerCount <= 1)) return emptyList()
        return UserRole.entries.filter { it != UserRole.Unknown && it != UserRole.Bot && (it != UserRole.Owner || actor == UserRole.Owner) }
    }

    fun actions(me: Long, target: OrganizationUser): List<UserAction> {
        manager(me, target) ?: return emptyList()
        return buildList {
            if (target.person.id != me) add(UserAction.Rename)
            if (roles(me, target).isNotEmpty()) add(UserAction.ChangeRole)
        }
    }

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
        if (mutable.value?.loading == true || mutable.value?.edit?.saving == true) return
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
                if (!stale) mutable.value = panel.copy(edit = mutable.value?.edit)
            } while (stale)
        }
    }

    internal fun invalidate() {
        val panel = mutable.value ?: return
        if (panel.loading || panel.edit?.saving == true) stale = true else open()
    }

    fun begin(target: OrganizationUser, action: UserAction) {
        val panel = mutable.value ?: return
        if (panel.loading || panel.edit != null || action !in panel.actions(client.me.id, target)) return
        mutable.value = panel.copy(edit = UserEdit(target, action))
    }

    fun cancel() {
        val panel = mutable.value ?: return
        if (panel.edit?.saving != true) mutable.value = panel.copy(edit = null)
    }

    fun save(change: UserMutation) {
        val panel = mutable.value ?: return
        val editor = panel.edit ?: return
        val target = editor.target
        if (panel.loading || editor.saving || editor.action !in panel.actions(client.me.id, target)) return
        val valid = when (change) {
            is UserMutation.Rename -> editor.action == UserAction.Rename && validFullName(change.name) &&
                change.name == change.name.trim() && change.name != target.person.name
            is UserMutation.ChangeRole -> editor.action == UserAction.ChangeRole && change.role != target.role &&
                change.role in panel.roles(client.me.id, target)
        }
        if (!valid) return
        mutable.value = panel.copy(edit = editor.copy(saving = true, problem = null))
        request = scope.launch {
            val failure = try {
                client.updateUser(target.person.id, change)
                null
            } catch (error: ChatFailure) { error.problem }
            ensureActive()
            mutable.value = panel.copy(edit = failure?.let { editor.copy(problem = it) })
            if (failure == null || stale) open()
        }
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }
}
