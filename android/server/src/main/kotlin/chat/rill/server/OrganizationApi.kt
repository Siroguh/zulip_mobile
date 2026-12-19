package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

internal fun retentionPolicy(days: Int, plan: Int, level: Int) = retention(days)?.let {
    RetentionPolicy(it, level >= 91 && plan in setOf(1, 3, 4, 10))
}

/** Use a short-lived snapshot to recheck the effective default before an organization-wide change. */
internal suspend fun Api.organizationRetention(): RetentionPolicy {
    val data = post("register", mapOf("event_types" to "[]", "fetch_event_types" to "[\"realm\"]", "include_subscribers" to "false"))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        fun integer(key: String) = (data[key] as? JsonPrimitive)?.intOrNull ?: throw ChatFailure(Problem.Server)
        return retentionPolicy(integer("realm_message_retention_days"), integer("realm_plan_type"), integer("zulip_feature_level"))
            ?: throw ChatFailure(Problem.Server)
    } finally {
        releaseQueue(queue)
    }
}

internal suspend fun Api.setOrganizationRetention(value: MessageRetention) {
    require(value != MessageRetention.Inherit)
    val result = form<JsonObject>("PATCH", "realm", mapOf("message_retention_days" to value.wire))
    if (result.string("result") != "success" || !result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty())
        throw ChatFailure(Problem.Server)
}
