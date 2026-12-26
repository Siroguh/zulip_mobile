package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class UserRole { Owner, Administrator, Moderator, Member, Guest, Bot, Unknown }
enum class FieldKind { ShortText, Paragraph, Choice, Date, Link, People, External, Pronouns, Unknown }

data class ProfileField(
    val id: Long, val name: String, val kind: FieldKind, val value: String,
    val hint: String = "", val options: Map<String, String> = emptyMap(), val people: List<Person> = emptyList(),
    val editable: Boolean = true, val required: Boolean = false, val summary: Boolean = false,
    val provider: String? = null, val pattern: String = "", val unresolvedPeople: Set<Long> = emptySet(),
) {
    val canEdit get() = editable && kind != FieldKind.Unknown
    val empty get() = if (kind == FieldKind.People) people.isEmpty() else value.isBlank()
    val display get() = when (kind) {
        FieldKind.People -> people.joinToString { it.name }
        FieldKind.Choice -> options[value] ?: value
        else -> value
    }
}

sealed interface ProfileOwner {
    // Directory selections retain only an identity; resolve names against the current directory and mutes.
    sealed interface Identity : ProfileOwner
    data object System : Identity
    data object None : Identity
    data object Unavailable : Identity
    data class Assigned(val id: Long) : Identity
    data class Visible(val person: Person, val active: Boolean) : ProfileOwner
}

internal val OrganizationUser.visibleAsOwner get() = person.name.isNotBlank() && accountKind == AccountKind.Human &&
    !system && !deleted && !imported

data class ProfileBot(val kind: BotKind, val owner: ProfileOwner)

data class Profile(
    val person: Person, val role: UserRole = UserRole.Unknown, val active: Boolean = true,
    val email: String? = null, val timezone: String = "", val joined: String = "",
    val fields: List<ProfileField> = emptyList(),
    val avatar: String? = null,
    val accountKind: AccountKind? = null,
    val imported: Boolean = false,
    val bot: ProfileBot? = null,
) {
    val summary get() = fields.filter { it.summary && it.kind != FieldKind.People && !it.empty }.take(2)
    val missing get() = fields.filter { it.required && it.empty }
}

interface ProfileClient {
    suspend fun profile(id: Long): Profile
    suspend fun profileKind(id: Long): AccountKind? = profile(id).takeIf { it.person.id == id }?.accountKind
    suspend fun profileByEmail(email: String): Profile
    suspend fun channelMemberships(id: Long): List<ChannelMembership>
    suspend fun isSubscribed(user: Long, channel: Long): Boolean
    suspend fun updateProfile(changes: List<ProfileField>)
    suspend fun setAvatar(png: ByteArray?): String?
}

data class ProfileEditor(val original: List<ProfileField>, val fields: List<ProfileField> = original,
                         val directory: List<Person> = emptyList(), val saving: Boolean = false) {
    fun change(input: ProfileField) = copy(fields = fields.map { field ->
        if (field.id != input.id) field
        else if (field.kind == FieldKind.People) field.copy(people = input.people.distinctBy { it.id })
        else field.copy(value = input.value)
    })
    val changes get() = fields.filterIndexed { index, field ->
        val before = original[index]
        if (field.kind == FieldKind.People) field.people.map { it.id } != before.people.map { it.id }
        else field.value.trim() != before.value.trim()
    }.map { it.copy(value = it.value.trim()) }
    val valid get() = changes.isNotEmpty() && fields.none { it.required && it.empty } &&
        changes.all { it.empty || it.kind != FieldKind.Choice || it.value in it.options }

    /** Retain edits by field ID only while the original value and definition still match. */
    internal fun rebase(current: List<ProfileField>, people: List<Person> = directory): ProfileEditor? {
        val changed = changes.mapTo(mutableSetOf()) { it.id }
        val latest = current.associateBy { it.id }
        if (original.any { it.id in changed && it != latest[it.id] }) return null
        val inputs = fields.associateBy { it.id }
        return ProfileEditor(current, current.map { if (it.id in changed) inputs.getValue(it.id) else it }, people)
    }
}

// A refreshed card can have identical text. Give each successful check a distinct identity
// so the UI replaces the previous callback even when all visible fields are unchanged.
class ProfileManagement internal constructor(internal val target: OrganizationUser)

data class ProfileState(
    val profile: Profile? = null,
    val busy: Boolean = false, val problem: Problem? = null,
    val editor: ProfileEditor? = null,
    val picture: Boolean = false,
    val conflict: Boolean = false,
    val linkedId: Long? = null,
    val previous: List<Long> = emptyList(),
    internal val management: ProfileManagement? = null,
) {
    val canManage get() = management != null && !busy && editor == null && !picture
}

class Profiles internal constructor(private val client: ChatClient, private val scope: CoroutineScope,
                                    private val cache: WorkspaceCache = WorkspaceCache(),
                                    private val users: OrganizationUsers? = null,
                                    private val guests: GuestDirectory? = null,
                                    private val muted: () -> Set<Long>? = { emptySet() }) {
    val subscriptions = ProfileSubscriptions(client, scope)
    private val mutable = MutableStateFlow<ProfileState?>(null)
    val state = mutable.asStateFlow()
    private val limits = MutableStateFlow<Change.AvatarSettings?>(null)
    val avatarSettings = limits.asStateFlow()
    private val links = MutableStateFlow<ProfileFieldLinks?>(null)
    val fieldLinks = links.asStateFlow()
    private var request: Job? = null
    private var managementCheck: Job? = null
    // A null delivery email revokes visibility, including during an in-flight lookup.
    private val pendingEmails = mutableMapOf<Long, String?>()

    internal fun emails(updates: Map<Long, String?>) {
        val panel = mutable.value ?: return
        if (panel.busy) pendingEmails.putAll(updates)
        mutable.value = panel.withEmails(updates)
    }

    private fun ProfileState.withEmails(updates: Map<Long, String?>): ProfileState {
        val card = profile ?: return this
        val id = card.person.id
        return if (id in updates) copy(profile = card.copy(email = updates[id])) else this
    }

    internal fun configure(settings: Change.AvatarSettings?) { limits.value = settings }

    internal fun apply(changes: Set<Change>) {
        subscriptions.apply(changes)
        if (Change.Disconnected in changes || Change.AccessDenied in changes) {
            clearManagement()
            links.value = null
            // Opening a browser pauses registration. Keep the profile and Back path on pause.
            if (Change.AccessDenied in changes && mutable.value?.linkedId != null) close()
            return
        }
        if (Change.Registered in changes) {
            val patterns = changes.filterIsInstance<Change.ExternalAccounts>().singleOrNull()?.patterns.orEmpty()
            links.value = changes.filterIsInstance<Change.MutedUsers>().singleOrNull()?.let {
                ProfileFieldLinks(patterns, it.ids - client.me.id)
            }
        }
        if (Change.Registered !in changes && Change.People !in changes && Change.ProfileFields !in changes) return
        val panel = mutable.value ?: return
        if (panel.editor != null || panel.picture || subscriptions.state.value != null || users?.state?.value?.managed != null) return
        val id = panel.profile?.person?.id ?: panel.linkedId ?: return
        val access = links.value
        if (panel.previous.isNotEmpty() && (access == null || id in access.muted)) return close()
        if (panel.previous.isNotEmpty() || panel.profile?.fields?.any { it.kind in profileLinkKinds && !it.empty } == true)
            openById(id, panel.linkedId != null, panel.previous)
    }

    internal fun muted(ids: Set<Long>) {
        val card = mutable.value?.profile
        val wasMuted = card?.person?.id in links.value?.muted.orEmpty()
        links.value = links.value?.copy(muted = ids)
        if (card?.person?.id in ids) clearManagement()
        else if (wasMuted && card != null) checkManagement(card)
        if (mutable.value?.linkedId in ids) close()
    }

    private fun clearManagement() {
        managementCheck?.cancel()
        users?.dismissManagement()
        mutable.value = mutable.value?.copy(management = null)
    }

    private fun checkManagement(profile: Profile) {
        val directory = users ?: return
        val queue = cache.queue ?: return
        val version = cache.directoryVersion
        fun visible() = muted()?.let { profile.person.id !in it } == true && cache.queue === queue
        if (!visible()) return
        managementCheck?.cancel()
        managementCheck = scope.launch {
            val target = try { directory.managementTarget(profile) } catch (_: ChatFailure) { null }
            ensureActive()
            val panel = mutable.value ?: return@launch
            if (visible() && version == cache.directoryVersion && panel.profile?.person == profile.person)
                mutable.value = panel.copy(management = target?.let(::ProfileManagement))
        }
    }

    fun manage(panel: ProfileState) {
        if (panel !== mutable.value || !panel.canManage || subscriptions.state.value != null) return
        val target = panel.management?.target ?: return
        val id = target.person.id
        if (panel.profile?.person != target.person || muted()?.contains(id) != false) return
        users?.manage(target) { openById(id, panel.linkedId != null, panel.previous) }
    }

    private fun currentField(owner: Long, field: ProfileField): ProfileState? {
        val panel = mutable.value ?: return null
        if (panel.busy || panel.editor != null || panel.picture || subscriptions.state.value != null) return null
        val card = panel.profile ?: return null
        return panel.takeIf { card.person.id == owner && card.fields.singleOrNull { it.id == field.id } == field }
    }

    fun website(owner: Long, field: ProfileField): ProfileWebsite? {
        currentField(owner, field) ?: return null
        return links.value?.website(owner, field)
    }

    fun openPerson(owner: Long, field: ProfileField, person: Person) {
        val panel = currentField(owner, field) ?: return
        val visible = links.value?.people(owner, field) ?: return
        if (owner == person.id || visible.singleOrNull { it.id == person.id } != person) return
        openById(person.id, true, panel.previous + owner)
    }

    internal fun directoryChanged(changes: Set<Change>) {
        if (Change.Disconnected in changes) clearManagement()
        if (users?.state?.value?.managed != null) return // Back rechecks the card and its previous path.
        val panel = mutable.value ?: return
        val card = panel.profile ?: return
        if (panel.editor != null || panel.picture && card.person.id == client.me.id) {
            if (changes.affectDirectory()) {
                clearManagement()
                checkManagement(card)
            }
            return
        }
        if (Change.Disconnected in changes) {
            request?.cancel()
            mutable.value = panel.copy(profile = card.copy(bot = null))
        } else if (changes.affectDirectory() && (card.bot != null || card.imported || Change.Registered in changes ||
                Change.People in changes || Change.AccountChanged in changes)) {
            // Recheck the bot itself before naming an owner after a transfer or loss of access.
            openById(card.person.id, panel.linkedId != null, panel.previous, refreshing = true)
        } else if (changes.affectDirectory() || !card.active && card.role == UserRole.Bot && changes.any { it is Change.UserPolicy }) {
            clearManagement()
            checkManagement(card)
        }
    }

    internal fun hideMutedOwner(ids: Set<Long>) {
        val panel = mutable.value ?: return
        val card = panel.profile ?: return
        val bot = card.bot ?: return
        val owner = bot.owner as? ProfileOwner.Visible ?: return
        if (owner.person.id in ids || card.person.id in ids)
            mutable.value = panel.copy(profile = card.copy(bot = bot.copy(owner = ProfileOwner.Unavailable)))
    }

    fun canChangePicture(profile: Profile, settings: Change.AvatarSettings?) = profile.person.id == client.me.id &&
        profile.active && settings != null && (!settings.restricted || profile.role in listOf(UserRole.Owner, UserRole.Administrator))

    fun picture() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val profile = panel.profile ?: return
        if (profile.avatar != null || canChangePicture(profile, limits.value)) mutable.value = panel.copy(picture = true)
    }

    suspend fun previewAvatar(): ByteArray {
        val url = mutable.value?.takeIf { it.picture }?.profile?.avatar ?: throw ChatFailure(Problem.Server)
        val bytes = PreviewBuffer()
        client.downloadAvatar(url, bytes)
        return bytes.toByteArray()
    }

    fun savePicture(png: ByteArray?) {
        val panel = mutable.value?.takeIf { it.picture && !it.busy } ?: return
        val profile = panel.profile ?: return
        val settings = limits.value ?: return
        if (!canChangePicture(profile, settings)) return
        if (png != null && (png.isEmpty() || png.size > settings.maxMiB * 1048576L)) return
        load(panel.copy(problem = null)) { panel.copy(profile = profile.copy(avatar = client.setAvatar(png)), picture = false, problem = null) }
    }

    fun close() {
        clearManagement()
        subscriptions.close()
        request?.cancel()
        pendingEmails.clear()
        mutable.value = null
    }

    fun back() {
        val panel = mutable.value ?: return
        if (users?.state?.value?.managed != null) return users.backFromProfile()
        if (panel.editor?.saving == true || panel.picture && panel.busy) return
        if (subscriptions.state.value != null) return subscriptions.back()
        if (panel.editor != null || panel.picture) {
            if (panel.editor != null) request?.cancel()
            pendingEmails.clear()
            mutable.value = panel.copy(editor = null, picture = false, busy = false, problem = null, conflict = false)
        } else if (panel.previous.isNotEmpty()) {
            // Recheck access and email visibility instead of restoring cached profile data.
            val access = links.value ?: return close()
            val previous = panel.previous.filterNot { it in access.muted }
            openById(previous.lastOrNull() ?: return close(), true, previous.dropLast(1))
        } else close()
    }

    fun open(id: Long, linked: Boolean = false) = openById(id, linked, emptyList())

    private fun openById(id: Long, linked: Boolean, previous: List<Long>, refreshing: Boolean = false) {
        val initial = ProfileState(linkedId = id.takeIf { linked }, previous = previous)
        load(initial, refreshing) {
            if (id <= 0) throw ChatFailure(Problem.Forbidden)
            val profile = client.profile(id)
            if (profile.person.id != id || previous.isNotEmpty() && !profile.active) throw ChatFailure(Problem.Forbidden)
            initial.copy(profile = profile)
        }
    }
    fun lookup(email: String) = load(ProfileState()) { ProfileState(client.profileByEmail(email.trim())) }

    // The card remains usable if the optional directory read is slow, restricted or incomplete.
    private suspend fun resolveOwner(profile: Profile) {
        val bot = profile.bot ?: return
        val id = (bot.owner as? ProfileOwner.Assigned)?.id ?: return
        val version = cache.directoryVersion
        fun allowed() = id > 0 && id != profile.person.id && muted()?.let { id !in it && profile.person.id !in it } == true
        val row = if (!allowed()) null else try {
            val index = cache.users
            if (index != null) index.byId[id] else client.organizationUsersById(setOf(id)).singleOrNull()
        } catch (_: ChatFailure) { null }
        currentCoroutineContext().ensureActive()
        val owner = if (row != null && version == cache.directoryVersion && allowed() && row.person.id == id && row.visibleAsOwner)
            ProfileOwner.Visible(row.person, row.active) else ProfileOwner.Unavailable
        val panel = mutable.value ?: return
        val current = panel.profile ?: return
        if (current.person.id == profile.person.id && current.bot == bot)
            mutable.value = panel.copy(profile = current.copy(bot = bot.copy(owner = owner)))
    }

    fun channels() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        subscriptions.open(panel.profile ?: return)
    }

    fun edit() {
        val current = mutable.value ?: return
        val profile = current.profile?.takeIf { it.person.id == client.me.id } ?: return
        val editor = ProfileEditor(profile.fields.filter { it.canEdit })
        val panel = current.copy(editor = editor)
        if (editor.fields.none { it.kind == FieldKind.People }) mutable.value = panel
        else load(panel) { panel.copy(editor = editor.copy(directory = client.people().sortedBy { it.name.lowercase() })) }
    }

    fun change(input: ProfileField) {
        val panel = mutable.value?.takeUnless { it.busy || it.conflict } ?: return
        val editor = panel.editor ?: return
        mutable.value = panel.copy(editor = editor.change(input), problem = null)
    }

    fun save() {
        val panel = mutable.value?.takeUnless { it.busy || it.conflict } ?: return
        val profile = panel.profile?.takeIf { it.person.id == client.me.id } ?: return
        val editor = panel.editor?.takeIf { it.valid } ?: return
        mutable.value = panel.copy(editor = editor.copy(saving = true), busy = true, problem = null)
        request = scope.launch {
            try {
                val latest = client.profile(profile.person.id)
                ensureActive()
                if (latest.person.id != profile.person.id || !latest.active) throw ChatFailure(Problem.Forbidden)
                val current = editor.rebase(latest.fields.filter { it.canEdit })
                val result = when {
                    current == null -> panel.copy(profile = latest, conflict = true, problem = null)
                    !current.valid -> {
                        val needsPeople = current.fields.any { it.kind == FieldKind.People } && current.directory.isEmpty()
                        val directory = if (needsPeople) client.people().sortedBy { it.name.lowercase() } else current.directory
                        panel.copy(profile = latest, editor = current.copy(directory = directory), problem = null)
                    }
                    else -> {
                        val updates = current.changes.associateBy { it.id }
                        client.updateProfile(updates.values.toList())
                        panel.copy(profile = latest.copy(fields = latest.fields.map { updates[it.id] ?: it }), editor = null, problem = null)
                    }
                }
                ensureActive()
                showResult(result)
            } catch (failure: ChatFailure) {
                ensureActive()
                showResult(panel.copy(problem = failure.problem))
            }
        }
    }

    // A personal edit or avatar upload may have started before a change in permissions.
    private fun showResult(result: ProfileState) {
        mutable.value = result.copy(management = null).withEmails(pendingEmails)
        pendingEmails.clear()
        result.profile?.let(::checkManagement)
    }

    private fun load(initial: ProfileState, refreshing: Boolean = false, block: suspend () -> ProfileState) {
        if (initial.profile == null) clearManagement()
        if (!refreshing) subscriptions.close()
        request?.cancel()
        pendingEmails.clear()
        mutable.value = initial.copy(busy = true)
        request = scope.launch {
            val version = cache.directoryVersion
            val result = try {
                val loaded = block()
                if (initial.profile == null) {
                    if (version != cache.directoryVersion) throw ChatFailure(Problem.DirectoryChanged)
                    if (loaded.profile == null || loaded.profile.person.id <= 0) throw ChatFailure(Problem.Forbidden)
                }
                loaded
            } catch (e: Exception) {
                initial.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
            ensureActive()
            if (initial.profile == null) result.profile?.let { guests?.learnProfile(it) }
            showResult(result)
            result.profile?.let { resolveOwner(it) }
        }
    }
}
