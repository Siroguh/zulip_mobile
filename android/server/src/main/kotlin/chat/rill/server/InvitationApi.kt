package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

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

    override suspend fun revokeInvitation(key: InviteKey) = change("DELETE",
        if (key.reusable) "invites/multiuse/${key.id}" else "invites/${key.id}")

    override suspend fun resendInvitation(id: Long) = change("POST", "invites/$id/resend")

    private suspend fun change(method: String, path: String) {
        val response = api.form<JsonObject>(method, path, emptyMap())
        if (response.string("result") != "success") throw ChatFailure(Problem.Server)
    }
}
