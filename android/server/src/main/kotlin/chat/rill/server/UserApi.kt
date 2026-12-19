package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

internal val BotKind.code get() = when (this) {
    BotKind.Generic -> 1
    BotKind.Incoming -> 2
    BotKind.Outgoing -> 3
    else -> throw ChatFailure(Problem.Server)
}

internal suspend fun Api.createBot(input: NewBot): Long {
    if (!input.valid) throw ChatFailure(Problem.Server)
    val response = post("bots", buildMap {
        put("full_name", input.name.trim())
        put("short_name", input.username.trim())
        put("bot_type", input.kind.code.toString())
        if (input.kind == BotKind.Outgoing) {
            put("payload_url", json.encodeToString(input.url.trim()))
            put("interface_type", if (input.format == WebhookFormat.Zulip) "1" else "2")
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
    val value = response["api_key"] as? JsonPrimitive
    if (response.string("result") != "success" || value?.isString != true || value.content.isBlank() ||
        value.content.any { it.isWhitespace() || it.isISOControl() }) throw ChatFailure(Problem.Server)
    return BotKey(value.content)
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
        is BotEdit -> form("PATCH", "bots/$id", when (change) {
            is BotEdit.Name -> mapOf("full_name" to change.name)
            is BotEdit.Address -> mapOf("short_name" to change.username)
            is BotEdit.Role -> mapOf("role" to change.role.code.toString())
            is BotEdit.Owner -> mapOf("bot_owner_id" to change.user.person.id.toString())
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
