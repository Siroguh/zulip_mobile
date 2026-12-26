package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import okhttp3.Request

internal val BotKind.code get() = when (this) {
    BotKind.Generic -> 1
    BotKind.Incoming -> 2
    BotKind.Outgoing -> 3
    else -> throw ChatFailure(Problem.Server)
}

private val WebhookFormat.code get() = if (this == WebhookFormat.Zulip) "1" else "2"

/** Only registration supplies services. Fetch a short-lived snapshot on demand, never a workspace cache. */
internal suspend fun Api.webhooks(ids: Set<Long>): Map<Long, WebhookService> {
    if (ids.isEmpty()) return emptyMap()
    val snapshot = post("register", mapOf("event_types" to """["realm_bot"]""", "fetch_event_types" to """["realm_bot"]"""))
    val queue = snapshot.string("queue_id")?.takeIf(String::isNotBlank) ?: throw ChatFailure(Problem.Server)
    try {
        val bots = snapshot["realm_bots"] as? JsonArray ?: throw ChatFailure(Problem.Server)
        val selected = mutableMapOf<Long, WebhookService>()
        for (bot in bots.filterIsInstance<JsonObject>()) {
            val id = bot.number("user_id") ?: continue
            if (id !in ids) continue
            if (id in selected) throw ChatFailure(Problem.Server)
            val service = (bot["services"] as? JsonArray)?.singleOrNull() as? JsonObject ?: throw ChatFailure(Problem.Server)
            val format = when (service.number("interface")) {
                1L -> WebhookFormat.Zulip
                2L -> WebhookFormat.Slack
                else -> throw ChatFailure(Problem.Server)
            }
            fun field(name: String) = (service[name] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
                ?: throw ChatFailure(Problem.Server)
            selected[id] = WebhookService(WebhookConfig(field("base_url"), format), field("token"))
        }
        if (selected.keys != ids) throw ChatFailure(Problem.Forbidden)
        return selected
    } finally {
        releaseQueue(queue)
    }
}

internal suspend fun Api.createUser(input: NewMember, password: String): Long? {
    if (!input.valid || input != input.normalized || password.isBlank()) throw ChatFailure(Problem.Rejected)
    val result = post("users", mapOf("email" to input.email, "password" to password, "full_name" to input.name))
    result.requireApplied()
    if (featureLevel in 1..29 && "user_id" !in result) return null
    return (result["user_id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
        ?: throw ChatFailure(Problem.Server)
}

internal suspend fun Api.createBot(input: NewBot): Long {
    if (!input.valid) throw ChatFailure(Problem.Server)
    val response = post("bots", buildMap {
        put("full_name", input.name.trim())
        put("short_name", input.username.trim())
        put("bot_type", input.kind.code.toString())
        if (input.kind == BotKind.Outgoing) {
            put("payload_url", json.encodeToString(input.url.trim()))
            put("interface_type", input.format.code)
        }
    })
    if (response.string("result") != "success" || response["ignored_parameters_unsupported"]?.let { (it as? JsonArray)?.isEmpty() != true } == true)
        throw ChatFailure(Problem.Server)
    // The creation response may include the bot key. Only the secure key dialog retrieves credentials.
    return response.number("user_id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
}

internal suspend fun Api.botKey(id: Long, regenerate: Boolean): BotKey {
    val path = "bots/$id/api_key"
    val response = if (regenerate) post("$path/regenerate", emptyMap()) else get<JsonObject>(path)
    return BotKey(response.apiKey())
}

internal fun JsonObject.apiKey(): String {
    val value = this["api_key"] as? JsonPrimitive
    if (string("result") != "success" || value?.isString != true || value.content.isBlank() ||
        value.content.any { it.isWhitespace() || it.isISOControl() }) throw ChatFailure(Problem.Server)
    return value.content
}

internal val UserRole.code get() = when (this) {
    UserRole.Owner -> 100
    UserRole.Administrator -> 200
    UserRole.Moderator -> 300
    UserRole.Member -> 400
    UserRole.Guest -> 600
    UserRole.Bot, UserRole.Unknown -> throw ChatFailure(Problem.Forbidden)
}

internal suspend fun Api.updateUser(id: Long, change: UserMutation) {
    val path = "users/$id"
    val response: JsonObject = when (change) {
        is BotEdit.Picture -> execute(Request.Builder().url(base + "bots/$id").patch(avatarBody(change.png)))
        is BotEdit.Name -> form("PATCH", "bots/$id", mapOf("full_name" to change.name))
        is BotEdit.Address -> form("PATCH", "bots/$id", mapOf("short_name" to change.username))
        is BotEdit.Role -> form("PATCH", "bots/$id", mapOf("role" to change.role.code.toString()))
        is BotEdit.Owner -> form("PATCH", "bots/$id", mapOf("bot_owner_id" to change.user.person.id.toString()))
        is BotEdit.Webhook -> form("PATCH", "bots/$id", buildMap {
            val value = change.updated
            if (!value.valid || value != value.normalized || value == change.original) throw ChatFailure(Problem.Server)
            // Older servers only update the interface alongside the URL, and reset it if omitted.
            if (featureLevel < 524 || change.original.url != value.url) put("service_payload_url", json.encodeToString(value.url))
            if (featureLevel < 524 || change.original.format != value.format) put("service_interface", value.format.code)
        })
        is UserMutation.Rename -> form("PATCH", path, mapOf("full_name" to if (featureLevel in 1..105) json.encodeToString(change.name) else change.name))
        is UserMutation.ChangeRole -> form("PATCH", path, mapOf("role" to change.role.code.toString()))
        is UserMutation.ProfileData -> form("PATCH", path, mapOf("profile_data" to profileData(change.fields).toString()))
        is UserMutation.Status -> {
            val status = change.value
            if (featureLevel < 407 || status.length > 60 || status == change.original) throw ChatFailure(Problem.Server)
            post("$path/status", buildMap {
                if (status.text != change.original.text) put("status_text", status.text)
                if (status.emoji != change.original.emoji) {
                    put("emoji_name", status.emoji?.name.orEmpty())
                    status.emoji?.let { put("emoji_code", it.code); put("reaction_type", it.type) }
                }
            })
        }
        UserMutation.Reactivate, is UserMutation.ReactivateBot -> post("$path/reactivate", emptyMap())
        UserMutation.DeactivateBot -> form("DELETE", "bots/$id", emptyMap())
        is UserMutation.Deactivate -> {
            if (change.length > 2000 || change.comment != null && featureLevel < 135 || change.delete.isNotEmpty() && featureLevel < 459)
                throw ChatFailure(Problem.Server)
            val query = if (change.delete.isEmpty()) emptyMap() else {
                val actions = buildJsonObject {
                    put("delete_profile", UserDeletion.Profile in change.delete)
                    put("delete_public_channel_messages", UserDeletion.PublicMessages in change.delete)
                    put("delete_private_channel_messages", UserDeletion.PrivateMessages in change.delete)
                    put("delete_direct_messages", UserDeletion.DirectMessages in change.delete)
                }
                mapOf("actions" to actions.toString())
            }
            form("DELETE", path, change.comment?.let { mapOf("deactivation_notification_comment" to it) }.orEmpty(), query)
        }
    }
    if (response.string("result") != "success") throw ChatFailure(Problem.Server)
    if (response["ignored_parameters_unsupported"]?.let { (it as? JsonArray)?.isEmpty() != true } == true)
        throw ChatFailure(if (change is UserMutation.Deactivate) Problem.PartialDeactivation else Problem.Server)
}
