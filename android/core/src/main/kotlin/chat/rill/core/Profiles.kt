package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class UserRole { Owner, Administrator, Moderator, Member, Guest, Bot, Unknown }
enum class FieldKind { ShortText, Paragraph, Choice, Date, Link, People, External, Pronouns, Unknown }

data class ProfileField(
    val id: Long, val name: String, val kind: FieldKind, val value: String,
    val hint: String = "", val options: Map<String, String> = emptyMap(), val people: List<Person> = emptyList(),
    val editable: Boolean = true, val required: Boolean = false,
) {
    val canEdit get() = editable && kind != FieldKind.Unknown
    val empty get() = if (kind == FieldKind.People) people.isEmpty() else value.isBlank()
    val display get() = when (kind) {
        FieldKind.People -> people.joinToString { it.name }
        FieldKind.Choice -> options[value] ?: value
        else -> value
    }
}

data class Profile(
    val person: Person, val role: UserRole = UserRole.Unknown, val active: Boolean = true,
    val email: String? = null, val timezone: String = "", val joined: String = "",
    val fields: List<ProfileField> = emptyList(),
    val avatar: String? = null,
)

interface ProfileClient {
    suspend fun profile(id: Long): Profile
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
}

data class ProfileState(
    val profile: Profile? = null,
    val busy: Boolean = false, val problem: Problem? = null,
    val editor: ProfileEditor? = null,
    val picture: Boolean = false,
)

class Profiles(private val client: ChatClient, private val scope: CoroutineScope) {
    val subscriptions = ProfileSubscriptions(client, scope)
    private val mutable = MutableStateFlow<ProfileState?>(null)
    val state = mutable.asStateFlow()
    private val limits = MutableStateFlow<Change.AvatarSettings?>(null)
    val avatarSettings = limits.asStateFlow()
    private var request: Job? = null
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

    fun canChangePicture(profile: Profile, settings: Change.AvatarSettings?) = profile.person.id == client.me.id &&
        profile.active && settings != null && (!settings.restricted || profile.role in listOf(UserRole.Owner, UserRole.Administrator))

    fun picture() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val profile = panel.profile ?: return
        if (profile.avatar != null || canChangePicture(profile, limits.value)) mutable.value = ProfileState(profile, picture = true)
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
        load(panel.copy(problem = null)) { ProfileState(profile.copy(avatar = client.setAvatar(png))) }
    }

    fun close() {
        subscriptions.close()
        request?.cancel()
        pendingEmails.clear()
        mutable.value = null
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.editor?.saving == true || panel.picture && panel.busy) return
        if (subscriptions.state.value != null) return subscriptions.back()
        if (panel.editor != null || panel.picture) {
            request?.cancel()
            pendingEmails.clear()
            mutable.value = ProfileState(panel.profile)
        } else close()
    }

    fun open(id: Long) = load(ProfileState()) { ProfileState(client.profile(id)) }
    fun lookup(email: String) = load(ProfileState()) { ProfileState(client.profileByEmail(email.trim())) }

    fun channels() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        subscriptions.open(panel.profile ?: return)
    }

    fun edit() {
        val profile = mutable.value?.profile?.takeIf { it.person.id == client.me.id } ?: return
        val editor = ProfileEditor(profile.fields.filter { it.canEdit })
        val panel = ProfileState(profile, editor = editor)
        if (editor.fields.none { it.kind == FieldKind.People }) mutable.value = panel
        else load(panel) { panel.copy(editor = editor.copy(directory = client.people().sortedBy { it.name.lowercase() })) }
    }

    fun change(input: ProfileField) {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val editor = panel.editor ?: return
        mutable.value = panel.copy(editor = editor.change(input), problem = null)
    }

    fun save() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val profile = panel.profile?.takeIf { it.person.id == client.me.id } ?: return
        val editor = panel.editor?.takeIf { it.valid } ?: return
        val updates = editor.changes.associateBy { it.id }
        mutable.value = panel.copy(editor = editor.copy(saving = true), busy = true, problem = null)
        request = scope.launch {
            try {
                client.updateProfile(updates.values.toList())
                ensureActive()
                mutable.value = ProfileState(profile.copy(fields = profile.fields.map { updates[it.id] ?: it })).withEmails(pendingEmails)
            } catch (failure: ChatFailure) {
                ensureActive()
                mutable.value = panel.copy(problem = failure.problem).withEmails(pendingEmails)
            }
            pendingEmails.clear()
        }
    }

    private fun load(initial: ProfileState, block: suspend () -> ProfileState) {
        subscriptions.close()
        request?.cancel()
        pendingEmails.clear()
        mutable.value = initial.copy(busy = true)
        request = scope.launch {
            val result = try { block() } catch (e: Exception) {
                initial.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
            ensureActive()
            mutable.value = result.withEmails(pendingEmails)
            pendingEmails.clear()
        }
    }
}
