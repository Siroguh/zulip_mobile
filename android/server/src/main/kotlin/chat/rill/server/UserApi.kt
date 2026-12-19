package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

internal val UserRole.code get() = when (this) {
    UserRole.Owner -> 100
    UserRole.Administrator -> 200
    UserRole.Moderator -> 300
    UserRole.Member -> 400
    UserRole.Guest -> 600
    UserRole.Bot, UserRole.Unknown -> throw ChatFailure(Problem.Forbidden)
}

internal suspend fun Api.updateUser(id: Long, change: UserMutation) {
    val fields = when (change) {
        is UserMutation.Rename -> mapOf("full_name" to if (featureLevel in 1..105) json.encodeToString(change.name) else change.name)
        is UserMutation.ChangeRole -> mapOf("role" to change.role.code.toString())
    }
    val response = form<JsonObject>("PATCH", "users/$id", fields)
    if (response.string("result") != "success" || !response["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
        throw ChatFailure(Problem.Server)
}
