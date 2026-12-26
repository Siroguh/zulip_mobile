package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MultipartBody
import okhttp3.Request

@Serializable internal data class UserCard(val user: ProfileUser)
@Serializable private data class AvatarResponse(@SerialName("avatar_url") val url: String?)
@Serializable private data class UserChannels(@SerialName("subscribed_channel_ids") val ids: Set<Long>)
@Serializable private data class SubscriptionStatus(@SerialName("is_subscribed") val subscribed: Boolean)
@Serializable internal data class ProfileFields(@SerialName("custom_fields") val fields: List<FieldDefinition>)
@Serializable internal data class FieldDefinition(
    val id: Long, val name: String, val type: Int, val order: Int, val hint: String = "",
    val required: Boolean = false,
    @SerialName("editable_by_user") val editable: Boolean = true,
    @SerialName("field_data") val data: String = "",
    @SerialName("use_for_user_matching") private val matching: Boolean = false,
    @SerialName("display_in_profile_summary") val summary: Boolean = false,
) {
    val kind get() = FieldKind.entries.getOrNull(type - 1) ?: FieldKind.Unknown
    val searchable get() = matching && (kind == FieldKind.ShortText || kind == FieldKind.External)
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
    @SerialName("is_bot") val bot: Boolean? = null,
    @SerialName("date_joined") val joined: String = "",
    @SerialName("profile_data") val values: Map<Long, JsonObject>? = null,
    val timezone: String = "", val role: Int = 0,
    @SerialName("avatar_url") val avatar: String? = null,
    @SerialName("email") val apiAddress: String? = null,
    @SerialName("is_imported_stub") val imported: Boolean = false,
    @SerialName("is_deleted") val deleted: Boolean = false,
    @SerialName("bot_type") val botType: Int? = null,
    // Explicit null means an ownerless legacy bot; an omitted field gives no information.
    @SerialName("bot_owner_id") val owner: Long? = 0,
    @SerialName("is_system_bot") val system: Boolean = false,
    @SerialName("is_cross_realm_bot") val crossRealm: Boolean = false,
) {
    val accountKind get() = displayKind(id, bot, botType, owner, system || crossRealm, joined)
    fun value(field: FieldDefinition) = (values?.get(field.id)?.get("value") as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private fun botDetails() = if (bot != true) null else ProfileBot(botType.botKind(), when {
        system || crossRealm -> ProfileOwner.System
        owner == null -> ProfileOwner.None
        owner <= 0 || owner == id -> ProfileOwner.Unavailable
        else -> ProfileOwner.Assigned(owner)
    })

    fun profile(definitions: List<FieldDefinition>, people: Map<Long, Person>): Profile {
        val fields = definitions.sortedBy { it.order }.map { field ->
            val value = value(field)
            val external = if (field.kind == FieldKind.External) field.customField().spec.takeIf { it.kind == FieldKind.External } else null
            val ids = if (field.kind == FieldKind.People) value.profileUserIds() else emptyList()
            // Keep unresolved selections intact for edits, but never offer them as profile links.
            val users = ids.map { people[it] ?: Person(it, "#$it") }
            ProfileField(field.id, field.name, field.kind, value, field.hint, field.options(), users, field.editable, field.required, field.summary,
                external?.provider, external?.pattern.orEmpty(), ids.filterNotTo(mutableSetOf()) { it in people })
        }
        return Profile(Person(id, name), userRole(role, bot == true), active, email, timezone, joined, fields, avatar, accountKind,
            imported, botDetails())
    }
}

private fun String.profileUserIds(): List<Long> {
    if (isBlank()) return emptyList()
    val array = runCatching { json.parseToJsonElement(this) }.getOrNull() as? JsonArray ?: return emptyList()
    return array.map { item ->
        if (item !is JsonPrimitive || item.isString) return emptyList()
        val id = item.content.toLongOrNull() ?: return emptyList()
        if (id <= 0 || item.content != id.toString()) return emptyList()
        id
    }.distinct()
}

@Serializable private class MentionMembers(val members: List<ProfileUser>)

/** Only request custom data if this organization opted into matching on an eligible field.
 * Don't keep the rest of the profile data or send the typed prefix to the server. */
internal suspend fun Api.mentionPeople(): MentionPeople = withContext(Dispatchers.Default) {
    val fields = if (featureLevel < 455) emptyList() else try {
        get<ProfileFields>("realm/profile_fields").fields.filter { it.searchable }.map { it.id }
    } catch (e: ChatFailure) {
        // A missing or restricted profile schema must not take away name completion.
        if (e.problem != Problem.Forbidden && e.problem != Problem.Server) throw e
        emptyList()
    }
    val params = if (fields.isEmpty()) emptyMap() else mapOf("include_custom_profile_fields" to "true")
    val users = get<MentionMembers>("users", params).members.filter { it.active }
    MentionPeople(users.map { Person(it.id, it.name) }, users.associate { user ->
        val address = user.email?.takeIf { it.isNotBlank() } ?: user.apiAddress
        val values = fields.mapNotNull { id -> user.values?.get(id)?.string("value")?.takeIf { it.isNotBlank() } }
        user.id to (listOfNotNull(address) + values)
    })
}

internal fun profileData(changes: List<ProfileField>, idsOnly: Boolean = false) = buildJsonArray {
    for (field in changes) {
        if (idsOnly) add(field.id) else addJsonObject {
            put("id", field.id)
            when {
                field.empty -> put("value", JsonNull)
                field.kind == FieldKind.People -> putJsonArray("value") { field.people.forEach { add(it.id) } }
                else -> put("value", field.value)
            }
        }
    }
}

internal fun avatarBody(png: ByteArray): MultipartBody {
    val upload = Upload("avatar.png", "image/png", png.size.toLong()) { png.inputStream() }
    return MultipartBody.Builder().setType(MultipartBody.FORM)
        .addFormDataPart("file", upload.name, StreamBody(upload)).build()
}

internal class ProfileApi(private val api: Api) : ProfileClient {
    override suspend fun setAvatar(png: ByteArray?): String? {
        val path = "users/me/avatar"
        if (png == null) return api.form<AvatarResponse>("DELETE", path, emptyMap()).url
        return api.execute<AvatarResponse>(Request.Builder().url(api.base + path).post(avatarBody(png))).url
    }

    override suspend fun updateProfile(changes: List<ProfileField>) {
        require(changes.isNotEmpty() && changes.all { it.canEdit && !(it.required && it.empty) })
        val remove = changes.all { it.empty }
        val data = profileData(changes, idsOnly = remove)
        api.form<JsonObject>(if (remove) "DELETE" else "PATCH", "users/me/profile_data", mapOf("data" to data.toString()))
    }

    override suspend fun profile(id: Long) = fetch(id.toString(), id)

    override suspend fun profileKind(id: Long): AccountKind? {
        val user = api.get<UserCard>("users/$id").user
        return user.accountKind.takeIf { user.id == id && user.name.isNotBlank() && !user.deleted }
    }

    override suspend fun profileByEmail(email: String): Profile {
        if ('@' !in email) throw ChatFailure(Problem.Address)
        val segment = api.base.toHttpUrl().newBuilder().addPathSegment(email).build().encodedPathSegments.last()
        return fetch(segment)
    }

    private suspend fun fetch(segment: String, expectedId: Long? = null): Profile {
        val user = api.get<UserCard>("users/$segment", mapOf("include_custom_profile_fields" to "true")).user
        if (expectedId != null && user.id != expectedId) throw ChatFailure(Problem.Server)
        if (user.id <= 0 || user.name.isBlank() || user.deleted || user.joined.isPlaceholderDate()) throw ChatFailure(Problem.Forbidden)
        if (user.accountKind == AccountKind.Bot) return user.profile(emptyList(), emptyMap())
        val fields = api.get<ProfileFields>("realm/profile_fields").fields
        val referenced = fields.filter { it.kind == FieldKind.People }.flatMapTo(mutableSetOf()) { user.value(it).profileUserIds() }
        val users = if (referenced.isNotEmpty())
            api.get<Members>("users").members.filter { it.id in referenced }.groupBy { it.id }.mapNotNull { (id, entries) ->
                entries.singleOrNull()?.takeIf { it.active && !it.deleted && it.name.isNotBlank() }?.let { id to it.person() }
            }.toMap() else emptyMap()
        return user.profile(fields, users)
    }

    override suspend fun isSubscribed(user: Long, channel: Long) =
        api.get<SubscriptionStatus>("users/$user/subscriptions/$channel").subscribed

    override suspend fun channelMemberships(id: Long): List<ChannelMembership> {
        val ids = api.get<UserChannels>("users/$id/channels").ids
        return api.get<Streams>("streams", mapOf("include_all" to "true")).streams
            .filterNot { it.archived }.map { ChannelMembership(it.info(), it.id in ids) }
    }
}
