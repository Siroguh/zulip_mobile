package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class OrganizationUser(
    val person: Person, val role: UserRole, val active: Boolean,
    val botOwner: Long? = null, val imported: Boolean = false,
    val botKind: BotKind? = null, val system: Boolean = false, val deleted: Boolean = false,
    val botRole: UserRole? = null, val botEmail: String? = null, val botAvatar: String? = null,
    val botIdentityKnown: Boolean = role != UserRole.Unknown,
    val deliveryEmail: String? = null,
    val botOwnerKnown: Boolean = true,
    // Supplemental metadata affects presentation only. Keep role and ownership tied to explicit is_bot.
    val displayIdentity: AccountKind? = null,
) {
    val accountKind get() = when {
        displayIdentity != null -> displayIdentity
        !botIdentityKnown -> null
        role == UserRole.Bot -> AccountKind.Bot
        else -> AccountKind.Human
    }
    val visibleEmail = when (accountKind) {
        AccountKind.Human -> deliveryEmail?.takeIf { !deleted && !system && it.isNotBlank() }
        AccountKind.Bot -> botEmail
        AccountKind.Conflict, null -> null
    }
}

enum class UserFilter { People, Active, Imported, Owners, Administrators, Moderators, Members, Guests, Bots, MyBots }

enum class UserOrder { Name, Role, Email, Id, LastActive }

data class UserListing(
    val directory: DirectoryLink = DirectoryLink.Active,
    val role: UserFilter = UserFilter.People,
    val order: UserOrder = UserOrder.Name,
    val search: String = "",
    val inactiveBots: Boolean = false,
    val botOwner: ProfileOwner.Identity? = null,
    val botKind: BotKind? = null,
    val botRole: UserRole? = null,
) {
    val bots get() = directory == DirectoryLink.Bots || directory == DirectoryLink.MyBots
    val inactive get() = directory.inactive || bots && inactiveBots
    val effectiveOrder get() = when {
        bots || order == UserOrder.LastActive && directory != DirectoryLink.Active -> UserOrder.Name
        else -> order
    }
}

private val byUserName = compareBy<OrganizationUser, String>(String.CASE_INSENSITIVE_ORDER) { it.person.name }.thenBy { it.person.id }

private class DirectorySearch(search: String) {
    private val query = search.trim()
    val empty = query.isEmpty()
    private val id = query.removePrefix("#").let { digits -> digits.toLongOrNull()?.takeIf { it.toString() == digits } }
    fun matches(user: OrganizationUser) = empty || user.person.id == id || user.person.name.contains(query, true) ||
        user.visibleEmail?.contains(query, true) == true
}

data class UserResults(val rows: List<OrganizationUser>, val activity: Map<Long, Long> = emptyMap())

internal suspend fun List<OrganizationUser>.orderedUsers(order: UserOrder, activity: Map<Long, Long> = emptyMap()): UserResults {
    // The index and all its role lists are already in name order.
    val comparator = when (order) {
        UserOrder.Name -> return UserResults(this)
        UserOrder.Role -> compareBy<OrganizationUser> { it.role }
        UserOrder.Email -> compareBy<OrganizationUser, String?>(nullsLast(String.CASE_INSENSITIVE_ORDER)) { it.visibleEmail }
        UserOrder.Id -> compareBy<OrganizationUser> { it.person.id }
        UserOrder.LastActive -> compareByDescending<OrganizationUser> { activity[it.person.id] }
    }.then(byUserName)
    val rows = if (size < 512) sortedWith(comparator) else withContext(Dispatchers.Default) { sortedWith(comparator) }
    return UserResults(rows, activity)
}

enum class UserAction { Rename, ChangeRole, Profile, Status, Deactivate, Reactivate, BotKey, BotAddress, BotOwner, BotPicture, Webhook, DeactivateBot, ReactivateBot }

enum class UserDeletion { Profile, PublicMessages, PrivateMessages, DirectMessages }

sealed interface UserMutation {
    data class Rename(val name: String) : UserMutation
    data class ChangeRole(val role: UserRole) : UserMutation
    data class ProfileData(val fields: List<ProfileField>) : UserMutation
    data class Status(val original: UserStatus, val value: UserStatus) : UserMutation
    data object DeactivateBot : UserMutation
    data class ReactivateBot(val owner: BotOwnerState) : UserMutation
    data class Deactivate(val comment: String? = null, val delete: Set<UserDeletion> = emptySet()) : UserMutation {
        val length get() = comment?.codePointCount(0, comment.length) ?: 0
        fun valid(panel: UsersPanel) = length <= 2000 && (comment == null || panel.canNotify) && panel.deletions.containsAll(delete)
    }
    data object Reactivate : UserMutation
}

data class UserEdit(val target: OrganizationUser, val action: UserAction, val saving: Boolean = false, val problem: Problem? = null,
                    val profile: ProfileEditor? = null, val conflict: Boolean = false, val status: ManagedStatus? = null,
                    val keyPanel: BotKeyPanel? = null, val webhook: WebhookEditor? = null)

/** Preserve directory order in each role, including the combined administrator list. */
private class UserRows {
    private val people = mutableListOf<OrganizationUser>()
    private val administrators = mutableListOf<OrganizationUser>()
    private val roles = mutableMapOf<UserRole, MutableList<OrganizationUser>>()

    fun add(user: OrganizationUser) {
        val role = if (user.accountKind == AccountKind.Bot) UserRole.Bot else user.role
        if (role != UserRole.Bot) people.add(user)
        if (role == UserRole.Owner || role == UserRole.Administrator) administrators.add(user)
        roles.getOrPut(role) { mutableListOf() }.add(user)
    }

    fun rows(filter: UserFilter): List<OrganizationUser> = when (filter) {
        UserFilter.People, UserFilter.Active, UserFilter.Imported -> people
        UserFilter.Administrators -> administrators
        UserFilter.Owners -> roles[UserRole.Owner].orEmpty()
        UserFilter.Moderators -> roles[UserRole.Moderator].orEmpty()
        UserFilter.Members -> roles[UserRole.Member].orEmpty()
        UserFilter.Guests -> roles[UserRole.Guest].orEmpty()
        UserFilter.Bots, UserFilter.MyBots -> roles[UserRole.Bot].orEmpty()
    }
}

class UserIndex(val rows: List<OrganizationUser>) {
    private val active = UserRows()
    private val imported = UserRows()
    private val deactivated = UserRows()
    var ownerCount = 0
        private set
    val byId = rows.associateBy {
        // The last-owner check is independent of the visible directory sections.
        if (it.active && it.role == UserRole.Owner) ownerCount++
        when {
            it.accountKind == null || it.accountKind == AccountKind.Conflict -> Unit
            !it.active -> deactivated.add(it)
            it.imported && it.accountKind == AccountKind.Human -> imported.add(it)
            else -> active.add(it)
        }
        it.person.id
    }

    fun matching(filter: UserFilter, inactive: Boolean, search: String, me: Long, muted: Set<Long>,
                 role: UserFilter = UserFilter.People): List<OrganizationUser> {
        if (inactive && (filter == UserFilter.Active || filter == UserFilter.Imported)) return emptyList()
        val group = when {
            inactive -> deactivated
            filter == UserFilter.Imported -> imported
            else -> active
        }
        val source = when (filter) {
            UserFilter.Active, UserFilter.Imported, UserFilter.People -> {
                if (role == UserFilter.Bots || role == UserFilter.MyBots) return emptyList()
                group.rows(role)
            }
            else -> group.rows(filter)
        }
        val query = DirectorySearch(search)
        if (query.empty && muted.isEmpty() && filter != UserFilter.MyBots) return source
        return source.filter { user ->
            (filter != UserFilter.MyBots || user.botOwnerKnown && user.botOwner == me && !user.system) &&
                user.person.id !in muted && query.matches(user)
        }
    }

    internal fun bots(inactive: Boolean) = (if (inactive) deactivated else active).rows(UserFilter.Bots)
}

internal suspend fun List<OrganizationUser>.orderedIndex(): UserIndex {
    fun build() = UserIndex(sortedWith(byUserName))
    return if (size < 512) build() else withContext(Dispatchers.Default) { build() }
}

data class UsersPanel(
    private val index: UserIndex = UserIndex(emptyList()), val loading: Boolean = false, val problem: Problem? = null,
    val edit: UserEdit? = null,
    val level: Int = 0, val deleteMessages: Boolean = false, val canRestoreBot: Boolean = false,
    val botDomain: String? = null, val avatarMiB: Int = 0,
    val managed: OrganizationUser? = null,
    val initialDirectory: DirectoryLink? = null,
) {
    constructor(users: List<OrganizationUser>, level: Int = 0, deleteMessages: Boolean = false) :
        this(UserIndex(users), level = level, deleteMessages = deleteMessages)
    val users get() = index.rows
    val canNotify get() = level >= 135
    val deletions get() = when {
        level < 459 -> emptyList()
        deleteMessages -> UserDeletion.entries
        else -> listOf(UserDeletion.Profile)
    }
    private val byId get() = index.byId
    private val ownerCount get() = index.ownerCount

    fun owner(bot: OrganizationUser) = byId[bot.botOwner]
    fun visibleOwner(id: Long, muted: Set<Long>) = byId[id]?.takeIf { id > 0 && id !in muted && it.visibleAsOwner }

    fun ownerIdentity(bot: OrganizationUser, muted: Set<Long>): ProfileOwner.Identity {
        val id = bot.botOwner
        return when {
            bot.system -> ProfileOwner.System
            !bot.botOwnerKnown -> ProfileOwner.Unavailable
            id == null -> ProfileOwner.None
            id == bot.person.id || visibleOwner(id, muted) == null -> ProfileOwner.Unavailable
            else -> ProfileOwner.Assigned(id)
        }
    }

    // Keep the owner picker independent of the bot keyword, type and role, including when those have no matches.
    suspend fun botOwners(inactive: Boolean, muted: Set<Long>, search: String): List<ProfileOwner.Identity> {
        fun select(): List<ProfileOwner.Identity> {
            val query = DirectorySearch(search)
            val owners = index.bots(inactive).asSequence().filter { it.person.id !in muted }
                .map { ownerIdentity(it, muted) }.toSet()
            val people = owners.filterIsInstance<ProfileOwner.Assigned>().map { byId.getValue(it.id) }
                .filter(query::matches).sortedWith(byUserName)
            return buildList {
                if (query.empty) addAll(owners.filterNot { it is ProfileOwner.Assigned })
                people.mapTo(this) { ProfileOwner.Assigned(it.person.id) }
            }
        }
        return if (users.size < 512) select() else withContext(Dispatchers.Default) { select() }
    }

    fun current(user: OrganizationUser) = byId[user.person.id] == user
    fun canConfigureEmbedded(me: Long, bot: OrganizationUser): Boolean {
        if (me <= 0 || bot.botKind != BotKind.Embedded || !bot.botIdentityKnown || bot.person.id <= 0 || bot.person.id == me ||
            byId.size != users.size || UserAction.BotKey !in actions(me, bot)) return false
        val actor = byId[me] ?: return false
        return actor.accountKind == AccountKind.Human && !actor.deleted && !actor.imported && !actor.system
    }
    internal fun creator(me: Long) = byId[me]?.takeIf {
        it.active && !it.deleted && !it.system && (it.role == UserRole.Owner || it.role == UserRole.Administrator)
    }
    fun canAddBot(me: Long): Boolean {
        val actor = byId[me] ?: return false
        return level >= 30 && !botDomain.isNullOrBlank() && actor.active && actor.role !in setOf(UserRole.Guest, UserRole.Bot, UserRole.Unknown)
    }
    fun ownerState(bot: OrganizationUser) = when {
        !bot.botOwnerKnown -> BotOwnerState.Unknown
        bot.botOwner == null -> BotOwnerState.Unchanged
        owner(bot) == null -> BotOwnerState.Unknown
        owner(bot)?.active == false -> BotOwnerState.Transfer
        else -> BotOwnerState.Unchanged
    }

    private fun manager(me: Long, target: OrganizationUser): UserRole? {
        if (!current(target) || target.deleted || target.system || target.displayIdentity != null || target.role == UserRole.Unknown) return null
        return byId[me]?.takeIf { it.active && (it.role == UserRole.Owner || it.role == UserRole.Administrator) }?.role
    }

    fun roles(me: Long, target: OrganizationUser): List<UserRole> {
        val actor = manager(me, target) ?: return emptyList()
        if (target.role == UserRole.Bot) {
            if (level < 130 || !target.active || target.imported || target.botRole == null || target.botRole == UserRole.Unknown ||
                target.botRole == UserRole.Owner && actor != UserRole.Owner) return emptyList()
        } else if (target.role == UserRole.Owner && (actor != UserRole.Owner || target.active && ownerCount <= 1)) return emptyList()
        return UserRole.entries.filter { it != UserRole.Unknown && it != UserRole.Bot && (it != UserRole.Owner || actor == UserRole.Owner) }
    }

    fun actions(me: Long, target: OrganizationUser): List<UserAction> {
        if (managed != null) {
            val actor = byId[me] ?: return emptyList()
            if (managed != target || byId.size != users.size || !actor.active || actor.system || actor.imported || actor.deleted ||
                actor.accountKind != AccountKind.Human || actor.role == UserRole.Unknown || target.imported || !target.botIdentityKnown)
                return emptyList()
            if (target.role == UserRole.Bot && !target.active && !canRestoreBot) return emptyList()
        }
        if (target.deleted || target.system || target.displayIdentity != null) return emptyList()
        if (target.role == UserRole.Bot) {
            if (target.botKind == null || target.imported || !current(target)) return emptyList()
            val actor = byId[me]?.takeIf { it.active } ?: return emptyList()
            val admin = manager(me, target) != null
            if (target.botOwner != me && !admin) return emptyList()
            return buildList {
                if (target.active && actor.role != UserRole.Guest && actor.role != UserRole.Bot && actor.role != UserRole.Unknown) {
                    add(UserAction.Rename)
                    if (avatarMiB > 0) add(UserAction.BotPicture)
                    if (level >= 447 && !botDomain.isNullOrBlank() && target.botEmail != null) add(UserAction.BotAddress)
                    if (roles(me, target).isNotEmpty()) add(UserAction.ChangeRole)
                    if (admin) add(UserAction.BotOwner)
                    if (target.botKind == BotKind.Outgoing) add(UserAction.Webhook)
                    add(UserAction.BotKey)
                }
                add(if (target.active) UserAction.DeactivateBot else UserAction.ReactivateBot)
            }
        }
        val actor = manager(me, target) ?: return emptyList()
        return buildList {
            if (target.person.id != me) add(UserAction.Rename)
            if (roles(me, target).isNotEmpty()) add(UserAction.ChangeRole)
            add(UserAction.Profile)
            if (target.person.id != me && !target.imported) {
                if (target.active && level >= 407) add(UserAction.Status)
                if (!target.active) add(UserAction.Reactivate)
                else if (target.role != UserRole.Owner || actor == UserRole.Owner && ownerCount > 1) add(UserAction.Deactivate)
            }
        }
    }

    fun matching(filter: UserFilter, inactive: Boolean, search: String, me: Long, muted: Set<Long>,
                 role: UserFilter = UserFilter.People) = index.matching(filter, inactive, search, me, muted, role)

    fun matching(listing: UserListing, me: Long, muted: Set<Long>): List<OrganizationUser> {
        val rows = matching(listing.directory.filter, listing.inactive, listing.search, me, muted, listing.role)
        if (!listing.bots) return rows
        val owner = listing.botOwner.takeIf { listing.directory == DirectoryLink.Bots }
        if (owner == null && listing.botKind == null && listing.botRole == null) return rows
        return rows.filter { bot ->
            (listing.botKind == null || listing.botKind == (bot.botKind ?: BotKind.Unknown)) &&
                (listing.botRole == null || listing.botRole == (bot.botRole ?: UserRole.Unknown)) &&
                (owner == null || owner == ownerIdentity(bot, muted))
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    fun results(listing: UserListing, me: Long, muted: Set<Long>, availability: Availability, privacy: PrivacyState): Flow<UserResults> = flow {
        fun select() = matching(listing, me, muted)
        val matches = if (users.size < 512) select() else withContext(Dispatchers.Default) { select() }
        val order = listing.effectiveOrder
        if (order == UserOrder.LastActive) {
            emitAll(availability.directoryActivity(matches, privacy).mapLatest { times -> matches.orderedUsers(order, times) })
        } else emit(matches.orderedUsers(order))
    }
}

/** Load the larger organization directory only while it is open. */
class OrganizationUsers internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                        private val cache: WorkspaceCache = WorkspaceCache(),
                        private val onStatus: (Long, UserStatus) -> Unit = { _, _ -> }) {
    private val mutable = MutableStateFlow<UsersPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false
    private var policy = Change.UserPolicy(0)
    private var avatarMiB = 0
    private var returnToProfile: (() -> Unit)? = null
    private var fromDirectory = false
    val bots = BotCreation(client, scope, { mutable.value }, ::invalidate)
    val creation = UserCreation(client, scope, { mutable.value }) {
        cache.clearDirectories()
        invalidate()
    }
    val exports = BotExports(client, scope) { mutable.value }
    val integrations = BotIntegrations(client, scope) { mutable.value }
    val embedded = EmbeddedBots(client, scope) { mutable.value }

    internal fun apply(changes: Set<Change>) {
        creation.apply(changes)
        exports.apply(changes)
        embedded.apply(changes)
        if (Change.Registered in changes || Change.Channels in changes || Change.Groups in changes || Change.People in changes)
            integrations.reload()
        val panel = mutable.value
        val edit = panel?.edit
        if (edit?.action == UserAction.Status) {
            val latest = changes.filterIsInstance<Change.Statuses>().singleOrNull()?.items?.get(edit.target.person.id)
            if (latest != null) {
                if (panel.loading || edit.saving) stale = true
                else mutable.value = panel.copy(edit = edit.copy(status = edit.status?.refresh(latest) ?: ManagedStatus(latest)))
            }
        }
        val updated = changes.filterIsInstance<Change.UserPolicy>().singleOrNull()
        val avatar = changes.filterIsInstance<Change.AvatarSettings>().singleOrNull()
        // A directory refresh can outlive a visibility change. Retire the old addresses and
        // their search/sort results immediately, including while an older read is in flight.
        if (Change.Registered in changes || Change.People in changes || Change.AccountChanged in changes || changes.any { it is Change.DeliveryEmails }) {
            mutable.value = mutable.value?.copy(index = UserIndex(emptyList()))
        }
        if (avatar != null || Change.Registered in changes) avatarMiB = avatar?.maxMiB ?: 0
        if (updated != null || Change.Registered in changes) policy = updated ?: Change.UserPolicy(0)
        if (updated != null || avatar != null || changes.affectDirectory() || changes.any { it is Change.DeliveryEmails } ||
            edit?.action == UserAction.Webhook && Change.BotService(edit.target.person.id) in changes) invalidate()
    }

    private suspend fun canDeleteMessages(): Boolean {
        val permission = policy.deleteMessages ?: return false
        if (client.me.id in permission.users) return true
        if (permission.groups.isEmpty()) return false
        val groups = client.groups().associateBy { it.id }
        return GroupDirectory(groups, emptyList()).allows(permission, client.me.id)
    }

    private suspend fun loadProfile(panel: UsersPanel, edit: UserEdit): UserEdit {
        if (UserAction.Profile !in panel.actions(client.me.id, edit.target)) return edit.copy(profile = null)
        val profile = client.profile(edit.target.person.id)
        if (profile.person != edit.target.person || profile.role != edit.target.role || profile.active != edit.target.active)
            return edit.copy(conflict = true)
        val fields = profile.fields.filter { it.kind != FieldKind.Unknown }
        val directory = panel.users.filter { it.active }.map { it.person }
        val original = edit.profile
        if (original == null) return edit.copy(profile = ProfileEditor(fields, directory = directory))
        val refreshed = original.rebase(fields, directory) ?: return edit.copy(conflict = true)
        return edit.copy(profile = refreshed)
    }

    private fun listing(index: UserIndex, managed: OrganizationUser? = mutable.value?.managed) =
        UsersPanel(index, level = policy.level, botDomain = policy.bots.domain, avatarMiB = avatarMiB, managed = managed)

    // Reactivation is the only possible action for an inactive bot. Check its creation grant
    // before offering the shortcut, and again when opening or refreshing the menu.
    private suspend fun managementListing(index: UserIndex, target: OrganizationUser?): UsersPanel {
        val panel = listing(index, target)
        if (target == null || target.active || target.role != UserRole.Bot) return panel
        val candidate = panel.copy(canRestoreBot = true)
        val me = client.me.id
        if (UserAction.ReactivateBot !in candidate.actions(me, target)) return panel
        return if (policy.bots.permits(index.byId.getValue(me), requireNotNull(target.botKind), client::groups)) candidate else panel
    }

    /** The small lookup only decides whether to offer the shortcut. Opening always checks a full directory,
     * including the other owners, before showing any actions. */
    internal suspend fun managementTarget(profile: Profile): OrganizationUser? {
        if (client.myKind == AccountKind.Bot || profile.imported || profile.role == UserRole.Unknown ||
            profile.accountKind == AccountKind.Conflict || profile.accountKind == AccountKind.Bot && profile.role != UserRole.Bot) return null
        val me = client.me.id
        val id = profile.person.id
        if (me <= 0 || id <= 0) return null
        val index = cache.users ?: UserIndex(client.organizationUsersById(setOf(me, id)))
        val target = index.byId[id] ?: return null
        if (target.person != profile.person || target.role != profile.role || target.active != profile.active ||
            profile.accountKind != null && target.accountKind != profile.accountKind) return null
        profile.bot?.let { bot ->
            if (bot.kind != BotKind.Unknown && bot.kind != target.botKind) return null
            val matches = when (val owner = bot.owner) {
                is ProfileOwner.Assigned -> owner.id == target.botOwner
                is ProfileOwner.Visible -> owner.person.id == target.botOwner
                ProfileOwner.None -> target.botOwner == null
                ProfileOwner.System -> false
                ProfileOwner.Unavailable -> true
            }
            if (!matches) return null
        }
        return target.takeIf { managementListing(index, it).actions(me, it).isNotEmpty() }
    }

    internal fun manage(target: OrganizationUser, back: () -> Unit) {
        val panel = mutable.value
        if (cache.queue == null || panel?.loading == true || panel?.edit != null || panel?.managed != null ||
            creation.state.value != null || bots.state.value != null || integrations.state.value != null || exports.state.value != null ||
            embedded.state.value != null) return
        fromDirectory = panel != null
        returnToProfile = back
        mutable.value = (panel ?: UsersPanel()).copy(managed = target)
        open()
    }

    fun backFromProfile() {
        val back = returnToProfile ?: return
        if (mutable.value?.edit?.saving == true) return
        dismissManagement()
        back()
    }

    internal fun dismissManagement() {
        val panel = mutable.value?.takeIf { it.managed != null } ?: return
        returnToProfile = null
        if (!fromDirectory || cache.queue == null) return close()
        exports.close()
        integrations.close()
        embedded.close()
        request?.cancel()
        mutable.value = panel.copy(managed = null, edit = null, loading = false)
        if (panel.loading || panel.edit?.saving == true || cache.users == null) open()
    }

    fun open() = openLinked(mutable.value?.initialDirectory)

    internal fun openLinked(directory: DirectoryLink?) {
        if (mutable.value?.loading == true || mutable.value?.edit?.saving == true) return
        if (mutable.value == null) cache.users?.let {
            mutable.value = listing(it).copy(initialDirectory = directory)
            bots.configure(policy.bots)
            return
        }
        cache.users = null
        val previous = mutable.value ?: UsersPanel(initialDirectory = directory)
        val editor = previous.edit
        val cleared = if (editor?.action == UserAction.BotKey) editor.copy(keyPanel = BotKeyPanel(uncertain = editor.keyPanel?.uncertain == true)) else editor
        mutable.value = previous.copy(loading = true, problem = null, edit = cleared)
        request = scope.launch {
            do {
                stale = false
                val version = cache.directoryVersion
                val panel = try {
                    val index = client.organizationUsers().orderedIndex()
                    ensureActive()
                    if (previous.managed != null && index.byId.size != index.rows.size) throw ChatFailure(Problem.DirectoryChanged)
                    val deleting = mutable.value?.edit?.action == UserAction.Deactivate && policy.level >= 459
                    val fresh = managementListing(index, previous.managed).copy(deleteMessages = deleting && canDeleteMessages())
                    ensureActive()
                    val edit = mutable.value?.edit
                    val result = when {
                        edit?.action == UserAction.Webhook -> {
                            val webhook = if (edit.action !in fresh.actions(client.me.id, edit.target)) null else {
                                val latest = client.webhook(edit.target.person.id)
                                edit.webhook?.refresh(latest) ?: WebhookEditor(latest)
                            }
                            fresh.copy(edit = edit.copy(webhook = webhook))
                        }
                        edit?.action == UserAction.ReactivateBot && fresh.managed == null && UserAction.ReactivateBot in fresh.actions(client.me.id, edit.target) -> {
                            val actor = index.byId.getValue(client.me.id)
                            fresh.copy(canRestoreBot = policy.bots.permits(actor, requireNotNull(edit.target.botKind), client::groups))
                        }
                        edit?.action == UserAction.Profile -> fresh.copy(edit = loadProfile(fresh, edit))
                        edit?.action == UserAction.Status && UserAction.Status in fresh.actions(client.me.id, edit.target) -> {
                            val latest = client.userStatus(edit.target.person.id)
                            fresh.copy(edit = edit.copy(status = edit.status?.refresh(latest) ?: ManagedStatus(latest)))
                        }
                        else -> fresh
                    }
                    ensureActive()
                    if (!stale && cache.queue != null && version == cache.directoryVersion && index.rows.size <= 20_000) cache.users = index
                    result
                } catch (error: ChatFailure) {
                    UsersPanel(problem = error.problem, managed = previous.managed)
                }
                ensureActive()
                if (!stale) {
                    mutable.value = panel.copy(initialDirectory = directory, edit = mutable.value?.edit?.let { panel.edit ?: it }?.takeIf {
                        panel.managed == null || it.action in panel.actions(client.me.id, it.target)
                    })
                    exports.reconcile(panel)
                    bots.configure(policy.bots)
                }
            } while (stale)
        }
    }

    internal fun invalidate() {
        cache.users = null
        val panel = mutable.value ?: return
        if (panel.loading || panel.edit?.saving == true) stale = true else open()
    }

    fun begin(target: OrganizationUser, action: UserAction) {
        val panel = mutable.value ?: return
        if (panel.loading || panel.edit != null || bots.state.value != null || creation.state.value != null ||
            embedded.state.value != null || action !in panel.actions(client.me.id, target)) return
        mutable.value = panel.copy(edit = UserEdit(target, action))
        if (target.role == UserRole.Bot || action != UserAction.Rename && action != UserAction.ChangeRole) open()
    }

    fun changeStatus(input: UserStatus) {
        val panel = mutable.value ?: return
        val edit = panel.edit ?: return
        val status = edit.status ?: return
        if (panel.loading || edit.saving || status.conflict || edit.action !in panel.actions(client.me.id, edit.target)) return
        mutable.value = panel.copy(edit = edit.copy(status = status.copy(input = input), problem = null))
    }

    suspend fun previewBotAvatar(bot: OrganizationUser): ByteArray {
        val panel = mutable.value ?: throw ChatFailure(Problem.Forbidden)
        val edit = panel.edit
        if (edit?.action != UserAction.BotPicture || bot != edit.target || edit.action !in panel.actions(client.me.id, bot))
            throw ChatFailure(Problem.Forbidden)
        val bytes = PreviewBuffer()
        client.downloadAvatar(bot.botAvatar ?: throw ChatFailure(Problem.Server), bytes)
        return bytes.toByteArray()
    }

    fun changeWebhook(input: WebhookConfig) {
        val panel = mutable.value ?: return
        val edit = panel.edit ?: return
        val webhook = edit.webhook ?: return
        if (panel.loading || edit.saving || webhook.conflict || edit.action !in panel.actions(client.me.id, edit.target)) return
        mutable.value = panel.copy(edit = edit.copy(webhook = webhook.copy(input = input), problem = null))
    }

    /** A webhook URL can contain credentials. Drop the entire editor, including any pending result. */
    fun dismissWebhook() {
        val panel = mutable.value ?: return
        val edit = panel.edit?.takeIf { it.action == UserAction.Webhook } ?: return
        request?.cancel()
        mutable.value = panel.copy(edit = null, loading = false)
        if (panel.loading || edit.saving || panel.problem != null) open()
    }

    fun confirmKeyReplacement(confirm: Boolean) {
        val panel = mutable.value ?: return
        val edit = panel.edit ?: return
        val key = edit.keyPanel ?: return
        if (panel.loading || edit.saving || edit.action !in panel.actions(client.me.id, edit.target) || key.uncertain) return
        mutable.value = panel.copy(edit = edit.copy(keyPanel = BotKeyPanel(confirming = confirm), problem = null))
    }

    fun requestBotKey(regenerate: Boolean) {
        val panel = mutable.value ?: return
        val edit = panel.edit ?: return
        val key = edit.keyPanel ?: return
        if (panel.loading || edit.saving || edit.action !in panel.actions(client.me.id, edit.target)) return
        if (regenerate != key.confirming || regenerate && key.uncertain || !regenerate && panel.level < 463) return
        val working = edit.copy(keyPanel = BotKeyPanel(rotating = regenerate), saving = true, problem = null)
        mutable.value = panel.copy(edit = working)
        request = scope.launch {
            var rotating = false
            val result = try {
                val latest = listing(client.organizationUsers().orderedIndex())
                ensureActive()
                if (stale || edit.action !in latest.actions(client.me.id, edit.target)) throw ChatFailure(Problem.DirectoryChanged)
                rotating = regenerate
                val value = client.botKey(edit.target.person.id, regenerate)
                edit.copy(keyPanel = BotKeyPanel(value, replaced = regenerate), problem = null)
            } catch (error: ChatFailure) {
                edit.copy(keyPanel = BotKeyPanel(uncertain = key.uncertain || rotating), problem = error.problem)
            }
            ensureActive()
            if (stale || result.problem == Problem.DirectoryChanged) {
                mutable.value = panel.copy(edit = edit.copy(keyPanel = BotKeyPanel(uncertain = key.uncertain || rotating), problem = result.problem))
                open()
            } else mutable.value = panel.copy(edit = result)
        }
    }

    fun forgetBotKey() {
        val panel = mutable.value ?: return
        val editor = panel.edit?.takeIf { it.action == UserAction.BotKey } ?: return
        if (editor.saving) request?.cancel()
        val uncertain = editor.keyPanel?.let { it.rotating || it.uncertain } == true
        mutable.value = panel.copy(edit = editor.copy(saving = false, keyPanel = BotKeyPanel(uncertain = uncertain), problem = null))
        if (stale) open()
    }

    fun changeField(input: ProfileField) {
        val panel = mutable.value ?: return
        val edit = panel.edit ?: return
        val profile = edit.profile ?: return
        if (panel.loading || edit.saving || edit.conflict || edit.action !in panel.actions(client.me.id, edit.target)) return
        mutable.value = panel.copy(edit = edit.copy(profile = profile.change(input), problem = null))
    }

    fun cancel() {
        val panel = mutable.value ?: return
        if (panel.edit?.saving != true) mutable.value = panel.copy(edit = null)
    }

    private fun valid(panel: UsersPanel, editor: UserEdit, change: UserMutation): Boolean {
        val target = editor.target
        if (editor.action !in panel.actions(client.me.id, target)) return false
        return when (change) {
            is BotEdit -> change.valid(panel, client.me.id, target, editor.action) &&
                (change !is BotEdit.Webhook || editor.webhook?.conflict == false && change == editor.webhook.change)
            is UserMutation.Rename -> target.role != UserRole.Bot && editor.action == UserAction.Rename && validFullName(change.name) &&
                change.name == change.name.trim() && change.name != target.person.name
            is UserMutation.ChangeRole -> target.role != UserRole.Bot && editor.action == UserAction.ChangeRole && change.role != target.role &&
                change.role in panel.roles(client.me.id, target)
            is UserMutation.ProfileData -> editor.action == UserAction.Profile && !editor.conflict &&
                editor.profile?.valid == true && change.fields == editor.profile.changes
            is UserMutation.Status -> editor.action == UserAction.Status && editor.status?.valid == true &&
                editor.status.original == change.original && editor.status.value == change.value
            is UserMutation.Deactivate -> editor.action == UserAction.Deactivate && change.valid(panel)
            UserMutation.Reactivate -> editor.action == UserAction.Reactivate
            UserMutation.DeactivateBot -> editor.action == UserAction.DeactivateBot
            is UserMutation.ReactivateBot -> editor.action == UserAction.ReactivateBot && panel.canRestoreBot &&
                panel.ownerState(target) == change.owner
        }
    }

    private suspend fun recheck(editor: UserEdit, change: UserMutation) {
        val version = cache.directoryVersion
        val index = client.organizationUsers().orderedIndex()
        val panel = listing(index)
        val fresh = when (change) {
            is UserMutation.Deactivate -> panel.copy(deleteMessages = change.delete.any { it != UserDeletion.Profile } && canDeleteMessages())
            is UserMutation.ReactivateBot -> {
                val actor = index.byId[client.me.id] ?: throw ChatFailure(Problem.DirectoryChanged)
                panel.copy(canRestoreBot = policy.bots.permits(actor, requireNotNull(editor.target.botKind), client::groups))
            }
            else -> panel
        }
        currentCoroutineContext().ensureActive()
        if (version != cache.directoryVersion || panel.managed != null && (stale || cache.queue == null) ||
            !valid(fresh, editor, change)) throw ChatFailure(Problem.DirectoryChanged)
    }

    fun save(change: UserMutation) {
        val panel = mutable.value ?: return
        val editor = panel.edit ?: return
        val target = editor.target
        if (panel.loading || editor.saving || editor.problem == Problem.PartialDeactivation || !valid(panel, editor, change)) return
        cache.users = null
        mutable.value = panel.copy(edit = editor.copy(saving = true, problem = null))
        request = scope.launch {
            val failure = try {
                recheck(editor, change)
                client.updateUser(target.person.id, change)
                ensureActive()
                cache.clearDirectories()
                null
            } catch (error: ChatFailure) { error.problem }
            ensureActive()
            if (failure == null && change is UserMutation.Status && !stale) onStatus(target.person.id, change.value)
            mutable.value = panel.copy(edit = failure?.let { editor.copy(problem = it) })
            if (failure == null && panel.managed != null) return@launch backFromProfile()
            if (failure == null || failure == Problem.DirectoryChanged || stale || change is UserMutation.Deactivate || change == UserMutation.Reactivate ||
                change == UserMutation.DeactivateBot || change is UserMutation.ReactivateBot || change is BotEdit) open()
        }
    }

    fun close() {
        if (bots.state.value?.saving == true || creation.state.value?.saving == true) return
        returnToProfile = null
        creation.close()
        bots.close()
        exports.close()
        integrations.close()
        embedded.close()
        request?.cancel()
        mutable.value = null
    }
}
