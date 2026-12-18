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
)

interface ProfileClient {
    suspend fun profile(id: Long): Profile
    suspend fun profileByEmail(email: String): Profile
    suspend fun userChannels(id: Long): List<Channel>
}

data class ProfileState(
    val profile: Profile? = null, val channels: List<Channel>? = null,
    val busy: Boolean = false, val problem: Problem? = null,
)

class Profiles(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<ProfileState?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null

    fun close() {
        request?.cancel()
        mutable.value = null
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.channels != null) {
            request?.cancel()
            mutable.value = ProfileState(panel.profile)
        } else close()
    }

    fun open(id: Long) = load(ProfileState()) { ProfileState(client.profile(id)) }
    fun lookup(email: String) = load(ProfileState()) { ProfileState(client.profileByEmail(email.trim())) }

    fun channels() {
        val profile = mutable.value?.profile ?: return
        load(ProfileState(profile, emptyList())) {
            ProfileState(profile, client.userChannels(profile.person.id).sortedBy { it.name.lowercase() })
        }
    }

    private fun load(initial: ProfileState, block: suspend () -> ProfileState) {
        request?.cancel()
        mutable.value = initial.copy(busy = true)
        request = scope.launch {
            val result = try { block() } catch (e: Exception) {
                initial.copy(problem = (e as? ChatFailure)?.problem ?: Problem.Server)
            }
            ensureActive()
            mutable.value = result
        }
    }
}
