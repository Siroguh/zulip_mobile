package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

internal fun JsonObject.pushDevices(removing: Boolean = false): List<PushDevice> {
    fun invalid(): Nothing = throw ChatFailure(Problem.Server)
    requireApplied()
    val level = (get("zulip_feature_level") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
    if (level < 468 || !removing && get("realm_push_notifications_enabled") != JsonPrimitive(true)) throw ChatFailure(Problem.Forbidden)
    val devices = get("devices") as? JsonObject ?: invalid()
    return devices.map { (key, value) ->
        val id = key.toLongOrNull()?.takeIf { it > 0 && it.toString() == key } ?: invalid()
        val row = value as? JsonObject ?: invalid()
        fun text(name: String): String? = when (val item = row[name]) {
            JsonNull -> null
            else -> (item as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content ?: invalid()
        }
        fun integer(name: String, max: Long): Long? = when (val item = row[name]) {
            JsonNull -> null
            else -> (item as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it in 0..max } ?: invalid()
        }
        val issue = when (text("push_registration_error_code")) {
            null -> null
            "INVALID_BOUNCER_PUBLIC_KEY" -> PushIssue.UpdateApp
            "REQUEST_EXPIRED" -> PushIssue.Expired
            else -> PushIssue.Failed
        }
        PushDevice(id, integer("push_token_last_updated_timestamp", 253402300799L), issue,
            integer("push_key_id", 0xffffffffL), text("push_token_id"), text("pending_push_token_id"))
    }.sortedWith(compareByDescending<PushDevice> { it.active }.thenByDescending { it.updated }.thenBy { it.id })
}

private suspend fun Api.deviceSnapshot(): JsonObject {
    val data = post("register", mapOf("event_types" to "[]", "fetch_event_types" to "[\"realm\",\"device\"]",
        "include_subscribers" to "false"))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try { return data } finally { releaseQueue(queue) }
}

internal suspend fun Api.pushRegistration(userId: Long, removing: Boolean = false): PushRegistration {
    verifyUser(userId)
    val snapshot = deviceSnapshot()
    val devices = snapshot.pushDevices(removing)
    // Level 468 added registration but not the matching sign-out operation.
    if (snapshot.getValue("zulip_feature_level").jsonPrimitive.int < 470) throw ChatFailure(Problem.Forbidden)
    return PushRegistration(this, devices, removing)
}

internal class PushApi(private val api: Api) : PushClient {
    override suspend fun pushDevices(): List<PushDevice> {
        if (api.featureLevel < 468) throw ChatFailure(Problem.Forbidden)
        return api.deviceSnapshot().pushDevices()
    }

    override suspend fun testPush(deviceId: Long) {
        // Omitting device_id, or sending it to a server that ignores it, targets every device.
        if (api.featureLevel < 468 || deviceId <= 0) throw ChatFailure(Problem.Forbidden)
        api.post("mobile_push/e2ee/test_notification", mapOf("device_id" to deviceId.toString())).requireApplied()
    }
}
