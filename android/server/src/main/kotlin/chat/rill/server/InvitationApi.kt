package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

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
                joined.mapTo(mutableSetOf()) { it.channel.id }, defaults)
        } catch (_: IllegalArgumentException) {
            throw ChatFailure(Problem.Server)
        } finally {
            api.releaseQueue(queue)
        }
    }

    override suspend fun createInviteLink(input: NewInvite): String {
        val response = api.post("invites/multiuse", buildMap {
            put("invite_as", input.role.code.toString())
            if (input.period != InvitePeriod.Default) put("invite_expires_in_minutes", input.minutes.toString())
            put("include_realm_default_subscriptions", input.defaults.toString())
            put("stream_ids", json.encodeToString(input.channels.map { it.channel.id }))
            if (input.groups.isNotEmpty()) put("group_ids", json.encodeToString(input.groups.map { it.id }))
            input.message?.let { put("welcome_message_custom_text", it) }
        })
        if (response.string("result") != "success" || response["ignored_parameters_unsupported"]?.let { (it as? JsonArray)?.isEmpty() != true } == true)
            throw ChatFailure(Problem.Server)
        return response.string("invite_link")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    }

    override suspend fun revokeInvitation(key: InviteKey) = change("DELETE",
        if (key.reusable) "invites/multiuse/${key.id}" else "invites/${key.id}")

    override suspend fun resendInvitation(id: Long) = change("POST", "invites/$id/resend")

    private suspend fun change(method: String, path: String) {
        val response = api.form<JsonObject>(method, path, emptyMap())
        if (response.string("result") != "success") throw ChatFailure(Problem.Server)
    }
}
