package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable private data class PresenceResponse(
    val presences: JsonObject,
    @SerialName("server_timestamp") val timestamp: Double,
    @SerialName("presence_last_update_id") val cursor: Long,
)

internal class AvailabilityApi(private val api: Api) : AvailabilityClient {
    override suspend fun userStatus(id: Long): UserStatus {
        val response = api.get<JsonObject>("users/$id/status")
        return (response["status"] as? JsonObject)?.userStatus() ?: throw ChatFailure(Problem.Server)
    }

    override suspend fun presence(cursor: Long, input: Boolean): PresencePage {
        val result = api.form<PresenceResponse>("POST", "users/me/presence", mapOf(
            "status" to "active", "last_update_id" to cursor.toString(), "new_user_input" to input.toString()))
        return PresencePage(result.presences.lastSeen(), result.timestamp.toLong(), result.cursor)
    }

    override suspend fun setStatus(status: UserStatus) {
        api.post("users/me/status", mapOf("status_text" to status.text, "emoji_name" to status.emoji?.name.orEmpty(),
            "emoji_code" to status.emoji?.code.orEmpty(), "reaction_type" to status.emoji?.type.orEmpty()))
    }
}

internal fun JsonObject.lastSeen() = entries.mapNotNull { (key, item) ->
    val id = key.toLongOrNull() ?: return@mapNotNull null
    val user = item as? JsonObject ?: return@mapNotNull null
    id to LastSeen(user.number("active_timestamp") ?: 0, user.number("idle_timestamp") ?: 0)
}.toMap()

internal fun JsonObject.userStatus(): UserStatus {
    val emoji = string("emoji_name")?.takeIf { it.isNotBlank() }?.let {
        Emoji(it, string("emoji_code").orEmpty(), string("reaction_type") ?: "unicode_emoji")
    }
    return UserStatus(string("status_text").orEmpty(), emoji)
}

internal fun List<JsonObject>.availabilityUpdates(snapshot: MutableMap<Long, UserStatus>): Set<Change> = buildSet {
    val online = mutableMapOf<Long, LastSeen>()
    val statuses = mutableMapOf<Long, UserStatus>()
    for (event in this@availabilityUpdates) when (event.string("type")) {
        "user_status" -> {
            val id = event.number("user_id") ?: continue
            if ("status_text" !in event && "emoji_name" !in event) continue
            val old = snapshot[id] ?: UserStatus()
            val next = UserStatus(event.string("status_text") ?: old.text,
                if ("emoji_name" in event) event.userStatus().emoji else old.emoji)
            if (next == UserStatus()) snapshot.remove(id) else snapshot[id] = next
            statuses[id] = next
        }
        "presence" -> (event["presences"] as? JsonObject)?.let { online.putAll(it.lastSeen()) }
    }
    if (online.isNotEmpty()) add(Change.Online(online))
    if (statuses.isNotEmpty()) add(Change.Statuses(statuses))
}
