package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.Request

@Serializable internal data class UserCard(val user: ProfileUser)
@Serializable private data class AvatarResponse(@SerialName("avatar_url") val url: String?)
@Serializable private data class UserChannels(@SerialName("subscribed_channel_ids") val ids: Set<Long>)
@Serializable internal data class ProfileFields(@SerialName("custom_fields") val fields: List<FieldDefinition>)
@Serializable internal data class FieldDefinition(
    val id: Long, val name: String, val type: Int, val order: Int, val hint: String = "",
    val required: Boolean = false,
    @SerialName("editable_by_user") val editable: Boolean = true,
    @SerialName("field_data") val data: String = "",
) {
    val kind get() = FieldKind.entries.getOrNull(type - 1) ?: FieldKind.Unknown
    fun options(): Map<String, String> {
        if (kind != FieldKind.Choice) return emptyMap()
        val choices = runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() ?: return emptyMap()
        return choices.entries.sortedBy { (_, option) -> (option as? JsonObject)?.number("order") }
            .mapNotNull { (key, option) -> (option as? JsonObject)?.string("text")?.let { key to it } }.toMap()
    }
}

@Serializable internal data class ProfileUser(
    @SerialName("user_id") val id: Long,
    @SerialName("full_name") val name: String,
    @SerialName("is_active") val active: Boolean = true,
    @SerialName("delivery_email") val email: String? = null,
    @SerialName("is_bot") val bot: Boolean = false,
    @SerialName("date_joined") val joined: String = "",
    @SerialName("profile_data") val values: Map<Long, JsonObject> = emptyMap(),
    val timezone: String = "", val role: Int = 0,
    @SerialName("avatar_url") val avatar: String? = null,
) {
    fun profile(definitions: List<FieldDefinition>, people: Map<Long, Person>): Profile {
        val userRole = if (bot) UserRole.Bot else when (role) {
            100 -> UserRole.Owner
            200 -> UserRole.Administrator
            300 -> UserRole.Moderator
            400 -> UserRole.Member
            600 -> UserRole.Guest
            else -> UserRole.Unknown
        }
        val fields = definitions.sortedBy { it.order }.map { field ->
            val value = values[field.id]?.string("value").orEmpty()
            val users = if (field.kind == FieldKind.People && value.isNotBlank()) {
                val ids = runCatching { json.decodeFromString<List<Long>>(value) }.getOrDefault(emptyList())
                ids.map { people[it] ?: Person(it, "#$it") }
            } else emptyList()
            ProfileField(field.id, field.name, field.kind, value, field.hint, field.options(), users, field.editable, field.required)
        }
        return Profile(Person(id, name), userRole, active, email, timezone, joined, fields, avatar)
    }
}

internal class ProfileApi(private val api: Api) : ProfileClient {
    override suspend fun setAvatar(png: ByteArray?): String? {
        val path = "users/me/avatar"
        if (png == null) return api.form<AvatarResponse>("DELETE", path, emptyMap()).url
        val upload = Upload("avatar.png", "image/png", png.size.toLong()) { png.inputStream() }
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("file", upload.name, StreamBody(upload)).build()
        return api.execute<AvatarResponse>(Request.Builder().url(api.base + path).post(body)).url
    }

    override suspend fun updateProfile(changes: List<ProfileField>) {
        require(changes.isNotEmpty() && changes.all { it.canEdit && !(it.required && it.empty) })
        val remove = changes.all { it.empty }
        val data = buildJsonArray {
            for (field in changes) {
                if (remove) add(field.id) else addJsonObject {
                    put("id", field.id)
                    when {
                        field.empty -> put("value", JsonNull)
                        field.kind == FieldKind.People -> putJsonArray("value") { field.people.forEach { add(it.id) } }
                        else -> put("value", field.value)
                    }
                }
            }
        }
        api.form<JsonObject>(if (remove) "DELETE" else "PATCH", "users/me/profile_data", mapOf("data" to data.toString()))
    }

    override suspend fun profile(id: Long) = fetch(id.toString()).also {
        if (it.person.id != id) throw ChatFailure(Problem.Server)
    }

    override suspend fun profileByEmail(email: String): Profile {
        if ('@' !in email) throw ChatFailure(Problem.Address)
        val segment = api.base.toHttpUrl().newBuilder().addPathSegment(email).build().encodedPathSegments.last()
        return fetch(segment)
    }

    private suspend fun fetch(segment: String): Profile {
        val user = api.get<UserCard>("users/$segment", mapOf("include_custom_profile_fields" to "true")).user
        if (user.bot) return user.profile(emptyList(), emptyMap())
        val fields = api.get<ProfileFields>("realm/profile_fields").fields
        val users = if (fields.any { it.kind == FieldKind.People && it.id in user.values })
            api.get<Members>("users").members.associate { it.id to it.person() } else emptyMap()
        return user.profile(fields, users)
    }

    override suspend fun userChannels(id: Long): List<Channel> {
        val ids = api.get<UserChannels>("users/$id/channels").ids
        if (ids.isEmpty()) return emptyList()
        return api.get<Streams>("streams", mapOf("include_all" to "true")).streams
            .filter { it.id in ids && !it.archived }.map(Stream::channel)
    }
}
