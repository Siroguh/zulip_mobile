package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*

private fun invalid(): Nothing = throw ChatFailure(Problem.Server)
private fun JsonElement?.positive() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: invalid()
private fun JsonObject.array(name: String) = get(name) as? JsonArray ?: invalid()

private fun JsonObject.candidates(): Set<Long> = buildSet {
    for (id in array("mentions")) add(id.positive())
    for (kind in listOf("pms", "huddles")) for (item in array(kind)) {
        for (id in (item as? JsonObject ?: invalid()).array("unread_message_ids")) add(id.positive())
    }
}

private fun JsonObject.target(me: Long, muted: Set<Long>): AlertTarget? {
    val id = get("id").positive()
    val sender = get("sender_id").positive()
    val flags = array("flags").map { (it as? JsonPrimitive)?.takeIf { flag -> flag.isString }?.content ?: invalid() }
    if (sender == me || sender in muted || "read" in flags || "collapsed" in flags) return null
    return when (string("type")) {
        "private" -> {
            val people = array("display_recipient").map { (it as? JsonObject)?.get("id").positive() }.toSet()
            if (me !in people || sender !in people) invalid()
            AlertTarget(id, people).takeUnless { people.any(muted::contains) }
        }
        "stream" -> AlertTarget(id, null).takeIf { "mentioned" in flags }
        else -> invalid()
    }
}

/** Snapshot unread IDs first, then ask for just the newest candidates that are still unread and unmuted. */
internal suspend fun Api.backgroundAlerts(me: Long, before: AlertCursor?): AlertCursor {
    val profile = get<User>("users/me")
    if (profile.id != me || !profile.active || profile.deleted) throw ChatFailure(Problem.Credentials)
    val types = """["message","update_message_flags","muted_users"]"""
    val data = post("register", mapOf("event_types" to types, "fetch_event_types" to types,
        "include_subscribers" to "false", "client_capabilities" to """{"empty_topic_name":true}"""))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: invalid()
    try {
        data.requireApplied()
        if (data.get("zulip_feature_level").positive() < 366) throw ChatFailure(Problem.Forbidden)
    } finally { releaseQueue(queue) }
    val muted = data.array("muted_users").map { (it as? JsonObject)?.get("id").positive() }.toSet()
    val candidates = (data["unread_msgs"] as? JsonObject ?: invalid()).candidates()
    // max_message_id is deprecated. Fall back to the newest message only when opting in:
    // later checks must never skip messages arriving after the snapshot.
    val latest = data.number("max_message_id")?.coerceAtLeast(0) ?: if (before == null) {
        val page = get<JsonObject>("messages", mapOf("anchor" to "newest", "num_before" to "1", "num_after" to "0"))
        page.requireApplied()
        page.array("messages").maxOfOrNull { (it as? JsonObject)?.get("id").positive() } ?: 0L
    } else candidates.maxOrNull() ?: 0L
    if (before == null) return AlertCursor(latest)
    val ids = candidates.filter { it > before.through }.sortedDescending().take(100).toMutableSet()
    before.target?.message?.takeIf { it in candidates }?.let(ids::add)
    if (ids.isEmpty()) return before.advance(latest, emptyList())
    val narrow = """[{"operator":"is","operand":"unread"},{"operator":"is","operand":"muted","negated":true}]"""
    val response = get<JsonObject>("messages", mapOf("message_ids" to json.encodeToString(ids.sorted()), "narrow" to narrow,
        "allow_empty_topic_name" to "true", "apply_markdown" to "false"))
    response.requireApplied()
    val eligible = response.array("messages").mapNotNull { item ->
        val row = item as? JsonObject ?: invalid()
        if (row["id"].positive() !in ids) invalid()
        row.target(me, muted)
    }
    return before.advance(latest, eligible)
}
