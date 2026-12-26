package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

internal class InvitationRejection(val delivery: InviteDelivery) : Exception()

internal fun invitationRejection(error: JsonObject): InvitationRejection? {
    if (error.string("result") != "error") return null
    if (error.string("code") == "BAD_REQUEST") return InvitationRejection(InviteDelivery(false))
    if (error.string("code") != "INVITATION_FAILED") return null
    fun flag(name: String) = (error[name] as? JsonPrimitive)?.booleanOrNull
    val sent = flag("sent_invitations") ?: return null
    val rejected = mutableListOf<String>()
    val inactive = mutableSetOf<String>()
    for (row in error["errors"] as? JsonArray ?: return null) {
        if (row !is JsonArray || row.size != 3) return null
        val address = (row[0] as? JsonPrimitive)?.contentOrNull?.lowercase() ?: return null
        rejected.add(address)
        if ((row[2] as? JsonPrimitive)?.booleanOrNull ?: return null) inactive.add(address)
    }
    val limit = when {
        flag("daily_limit_reached") == true -> InviteLimit.Daily
        flag("license_limit_reached") == true -> InviteLimit.Licenses
        else -> null
    }
    return InvitationRejection(InviteDelivery(sent, rejected, inactive, limit))
}

@Serializable
internal class InviteResponse(private val invites: List<WireInvitation>) {
    fun snapshot(): InvitationList {
        val links = mutableMapOf<InviteKey, String>()
        val seen = mutableSetOf<InviteKey>()
        val items = invites.map { row ->
            val key = InviteKey(row.id, row.reusable)
            if (row.id <= 0 || !seen.add(key) || row.reusable != (row.email == null) || row.email?.isBlank() == true ||
                row.created !in 0..253402300799L || row.expires != null && row.expires !in 0..253402300799L)
                throw ChatFailure(Problem.Server)
            if (key.reusable && row.url != null) links[key] = row.url
            Invitation(key, row.email, userRole(row.role, false), row.creator, row.created, row.expires, row.notify)
        }
        return InvitationList(items, links)
    }
}

@Serializable
internal class WireInvitation(
    val id: Long, @SerialName("is_multiuse") val reusable: Boolean,
    val email: String? = null, @SerialName("link_url") val url: String? = null,
    @SerialName("invited_as") val role: Int, @SerialName("invited_by_user_id") val creator: Long,
    @SerialName("invited") val created: Long, @SerialName("expiry_date") val expires: Long?,
    @SerialName("notify_referrer_on_join") val notify: Boolean = true,
)

internal class InvitationApi(private val api: Api) : InvitationClient {
    override suspend fun invitations() = api.get<InviteResponse>("invites").snapshot()

    override suspend fun inviteOptions(): InviteOptions {
        val actor = api.get<User>("users/me")
        if (actor.bot || !actor.active) throw ChatFailure(Problem.Forbidden)
        val data = api.post("register", mapOf("event_types" to "[]", "include_subscribers" to "false",
            "fetch_event_types" to """["realm","realm_user_groups","subscription","default_streams"]"""))
        val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
        try {
            val level = data.number("zulip_feature_level")?.toInt() ?: throw ChatFailure(Problem.Server)
            val groups = json.decodeFromJsonElement<List<GroupWire>>(data["realm_user_groups"] ?: throw ChatFailure(Problem.Server))
            val directory = GroupDirectory(groups.map { it.group() }.associateBy { it.id }, emptyList())
            fun channels(key: String) = json.decodeFromJsonElement<List<Stream>>(data[key] ?: throw ChatFailure(Problem.Server))
                .filterNot { it.archived }.map { it.info() }
            val joined = channels("subscriptions")
            val defaults = (data["realm_default_streams"] as? JsonArray ?: throw ChatFailure(Problem.Server)).mapTo(mutableSetOf()) {
                (if (level >= 330) (it as? JsonPrimitive)?.longOrNull else (it as? JsonObject)?.number("stream_id"))
                    ?: throw ChatFailure(Problem.Server)
            }
            return inviteOptions(actor.id, userRole(actor.role, false), level, directory,
                data["realm_create_multiuse_invite_group"]?.permission(), data["realm_can_add_subscribers_group"]?.permission(),
                data["realm_can_manage_all_groups"]?.permission(), joined + channels("unsubscribed") + channels("never_subscribed"),
                joined.mapTo(mutableSetOf()) { it.channel.id }, defaults, data["realm_can_invite_users_group"]?.permission(),
                data.number("realm_invite_to_realm_policy")?.toInt())
        } catch (_: IllegalArgumentException) {
            throw ChatFailure(Problem.Server)
        } finally {
            api.releaseQueue(queue)
        }
    }

    private suspend fun create(input: NewInvite, notifyChoice: Boolean): JsonObject {
        val email = input.method == InviteMethod.Email
        if (!input.validPeriod || email && (!input.validAddresses || !notifyChoice && !input.notify)) throw ChatFailure(Problem.Server)
        val response = api.post(if (email) "invites" else "invites/multiuse", buildMap {
            if (email) {
                put("invitee_emails", input.recipients.joinToString(","))
                if (notifyChoice) put("notify_referrer_on_join", input.notify.toString())
            }
            put("invite_as", input.role.code.toString())
            if (input.period != InvitePeriod.Default) put("invite_expires_in_minutes", input.minutes.toString())
            put("include_realm_default_subscriptions", input.defaults.toString())
            put("stream_ids", json.encodeToString(input.channels.map { it.channel.id }))
            if (input.groups.isNotEmpty()) put("group_ids", json.encodeToString(input.groups.map { it.id }))
            input.message?.let { put("welcome_message_custom_text", it) }
        })
        if (response.string("result") != "success" || response["ignored_parameters_unsupported"]?.let { (it as? JsonArray)?.isEmpty() != true } == true)
            throw ChatFailure(Problem.Server)
        return response
    }

    override suspend fun createInviteLink(input: NewInvite): String {
        if (input.method != InviteMethod.Link) throw ChatFailure(Problem.Server)
        val response = create(input, false)
        return response.string("invite_link")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    }

    override suspend fun sendInvitations(input: NewInvite, notifyChoice: Boolean): InviteDelivery {
        if (input.method != InviteMethod.Email) throw ChatFailure(Problem.Server)
        return try {
            create(input, notifyChoice)
            InviteDelivery(true)
        } catch (failure: InvitationRejection) {
            val result = failure.delivery
            val recipients = input.recipients.associateBy { it.lowercase() }
            val rejected = result.rejected.map { recipients[it] ?: throw ChatFailure(Problem.Server) }.distinct()
            if (result.sent && (rejected.isEmpty() || rejected.size >= recipients.size)) throw ChatFailure(Problem.Server)
            result.copy(rejected = rejected, inactive = rejected.filterTo(mutableSetOf()) { it.lowercase() in result.inactive })
        }
    }

    override suspend fun revokeInvitation(key: InviteKey) = change("DELETE",
        if (key.reusable) "invites/multiuse/${key.id}" else "invites/${key.id}")

    override suspend fun resendInvitation(id: Long) = change("POST", "invites/$id/resend")

    private suspend fun change(method: String, path: String) {
        val response = api.form<JsonObject>(method, path, emptyMap())
        if (response.string("result") != "success") throw ChatFailure(Problem.Server)
    }
}
