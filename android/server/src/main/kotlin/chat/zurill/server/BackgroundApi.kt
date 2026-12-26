package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient

private fun invalid(): Nothing = throw ChatFailure(Problem.Server)
private fun JsonElement?.positive() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 } ?: invalid()
private fun JsonObject.array(name: String) = get(name) as? JsonArray ?: invalid()

internal suspend fun Api.verifyUser(me: Long, client: OkHttpClient = http): User {
    val profile = get<User>("users/me", client = client)
    if (profile.id != me || !profile.active || profile.deleted) throw ChatFailure(Problem.Credentials)
    return profile
}

/** Require complete routing fields before constructing a conversation. In particular,
 * Direct.of normalizes away self and duplicates, and a missing subject isn't general chat. */
internal suspend fun Api.alertConversation(me: Person, target: AlertTarget, muted: Set<Long>): Conversation {
    val narrow = """[{"operator":"is","operand":"unread"},{"operator":"is","operand":"muted","negated":true}]"""
    val response = get<JsonObject>("messages", mapOf("message_ids" to "[${target.message}]", "narrow" to narrow,
        "allow_empty_topic_name" to "true", "apply_markdown" to "false"))
    response.requireApplied()
    val row = response.array("messages").singleOrNull() as? JsonObject ?: invalid()
    val sender = row["sender_id"].positive()
    if (row["id"].positive() != target.message || sender == me.id || sender in muted || row.array("flags").any {
            it !is JsonPrimitive || !it.isString || it.content == "read" || it.content == "collapsed"
        }) throw ChatFailure(Problem.Forbidden)
    fun text(field: String) = (row[field] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
    return when (text("type")) {
        "private" -> {
            val ids = row.array("display_recipient").map { (it as? JsonObject)?.get("id").positive() }
            if (me.id !in ids || sender !in ids || ids.distinct().size != ids.size || ids.toSet() != target.participants) invalid()
            Conversation.Direct.of(ids.map { Person(it, "") }, me)
        }
        "stream" -> Conversation.Thread(Channel(row["stream_id"].positive(), text("display_recipient")), text("subject"))
        else -> invalid()
    }
}

/** Since feature level 213, count includes followed and unmuted exceptions.
 * Zulip counts every PM. Zurill also hides one-to-one DMs with muted users. */
internal suspend fun Api.unreadTotal(me: Long): UnreadTotal {
    verifyUser(me)
    val types = """["message","update_message_flags","muted_users"]"""
    val data = post("register", mapOf("event_types" to types, "fetch_event_types" to types, "include_subscribers" to "false"))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: invalid()
    try {
        data.requireApplied()
        if (data.get("zulip_feature_level").positive() < 213) throw ChatFailure(Problem.Forbidden)
        return withContext(Dispatchers.Default) {
            val muted = data.array("muted_users").map { (it as? JsonObject)?.get("id").positive() }.toSet()
            val unread = data["unread_msgs"] as? JsonObject ?: invalid()
            val count = (unread["count"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
            val partial = (unread["old_unreads_missing"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: invalid()
            var visible = count
            for (item in unread.array("pms")) {
                val pm = item as? JsonObject ?: invalid()
                if ((pm["other_user_id"] ?: pm["sender_id"]).positive() in muted) {
                    val hidden = pm.array("unread_message_ids").size
                    if (hidden > visible) invalid()
                    visible -= hidden
                }
            }
            if (visible < 0) invalid()
            UnreadTotal(visible, partial)
        }
    } finally { releaseQueue(queue) }
}

private fun JsonObject.candidates(): Set<Long> = buildSet {
    for (id in array("mentions")) add(id.positive())
    for (kind in listOf("pms", "huddles")) for (item in array(kind)) {
        for (id in (item as? JsonObject ?: invalid()).array("unread_message_ids")) add(id.positive())
    }
}

private fun JsonObject.target(me: Long, muted: Set<Long>, personal: Set<Long>, channels: ChannelAlerts?): AlertTarget? {
    val id = get("id").positive()
    val sender = get("sender_id").positive()
    val flags = array("flags").map { (it as? JsonPrimitive)?.takeIf { flag -> flag.isString }?.content ?: invalid() }
    if (sender == me || sender in muted || "read" in flags || "collapsed" in flags) return null
    return when (string("type")) {
        "private" -> {
            if (id !in personal) return null
            val people = array("display_recipient").map { (it as? JsonObject)?.get("id").positive() }.toSet()
            if (me !in people || sender !in people) invalid()
            AlertTarget(id, people).takeUnless { people.any(muted::contains) }
        }
        "stream" -> {
            val mention = id in personal && "mentioned" in flags
            if (!mention && channels?.matches(this, "has_alert_word" in flags) != true) return null
            val subject = (get("subject") as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
            AlertTarget(id, null, channel = !mention, topic = AlertTarget.topic(get("stream_id").positive(), subject))
        }
        else -> invalid()
    }
}

/** Snapshot unread IDs first, then ask for just the newest candidates that are still unread and unmuted. */
internal suspend fun Api.backgroundAlerts(me: Long, before: AlertCursor?, scope: AlertScope = AlertScope(),
                                          resumedAt: Long? = null, details: AlertDetails = AlertDetails()): AlertCursor {
    // The pooled connection can go stale between alerts. Only the initial profile GET may retry.
    verifyUser(me, http.newBuilder().retryOnConnectionFailure(true).build())
    val types = """["message","update_message_flags","muted_users"]"""
    val fetch = when {
        scope.channels -> """["message","update_message_flags","muted_users","user_topic","subscription","user_settings"]"""
        scope.words -> """["message","update_message_flags","muted_users","user_topic","subscription"]"""
        else -> types
    }
    val capabilities = if (scope.channels) clientCapabilities("empty_topic_name", "user_settings_object", notificationSettingsNull = true)
        else clientCapabilities("empty_topic_name", notificationSettingsNull = false)
    val data = post("register", mapOf("event_types" to types, "fetch_event_types" to fetch,
        "include_subscribers" to "false", "client_capabilities" to capabilities))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: invalid()
    try {
        data.requireApplied()
        if (data.get("zulip_feature_level").positive() < 366) throw ChatFailure(Problem.Forbidden)
    } finally { releaseQueue(queue) }
    val muted = data.array("muted_users").map { (it as? JsonObject)?.get("id").positive() }.toSet()
    val unread = data["unread_msgs"] as? JsonObject ?: invalid()
    val personal = unread.candidates()
    val activity = if (scope.includesChannels) ChannelAlerts.from(data, unread, scope) else null
    // max_message_id is deprecated. Fall back to the newest message only when opting in:
    // later checks must never skip messages arriving after the snapshot.
    val latest = data.number("max_message_id")?.coerceAtLeast(0) ?: if (before == null) {
        val page = get<JsonObject>("messages", mapOf("anchor" to "newest", "num_before" to "1", "num_after" to "0"))
        page.requireApplied()
        page.array("messages").maxOfOrNull { (it as? JsonObject)?.get("id").positive() } ?: 0L
    } else maxOf(personal.maxOrNull() ?: 0L, activity?.through ?: 0L)
    if (before == null) return AlertCursor(latest)
    // Keep room for DMs and mentions even when a busy channel fills the queue.
    val ids = personal.filter { it > before.through }.sortedDescending().take(100).toMutableSet()
    if (activity != null && ids.size < 100) ids += activity.ids.filter { it > before.through && it !in ids && it !in activity.wordOnly }
        .sortedDescending().take(100 - ids.size)
    // Let Zulip filter the remaining topics. Never fetch the user's word list or
    // download a busy channel's unrelated messages to search their text locally.
    val words = mutableSetOf<Long>()
    if (activity != null && ids.size < 100) words += activity.wordOnly.filter { it > before.through && it !in ids }
        .sortedDescending().take(100 - ids.size)
    for (target in before.targets) {
        val id = target.message
        when {
            id in personal -> ids.add(id)
            activity != null && id in activity.wordOnly -> words.add(id)
            activity != null && id in activity.ids -> ids.add(id)
        }
    }
    val previews = mutableMapOf<AlertTarget, AlertPreview>()
    suspend fun check(selected: Set<Long>, alerted: Boolean): List<AlertTarget> {
        if (selected.isEmpty()) return emptyList()
        val condition = if (alerted) """,{"operator":"is","operand":"alerted"}""" else ""
        val narrow = """[{"operator":"is","operand":"unread"},{"operator":"is","operand":"muted","negated":true}$condition]"""
        val response = get<JsonObject>("messages", mapOf("message_ids" to json.encodeToString(selected.sorted()), "narrow" to narrow,
            "allow_empty_topic_name" to "true", "apply_markdown" to details.message.toString()))
        response.requireApplied()
        val remaining = selected.toMutableSet()
        return response.array("messages").mapNotNull { item ->
            val row = item as? JsonObject ?: invalid()
            if (!remaining.remove(row["id"].positive())) invalid()
            // Zulip timestamps are UTC seconds. Include the entire resume second in the pause.
            if (resumedAt != null && row["timestamp"].positive() <= resumedAt) return@mapNotNull null
            val target = row.target(me, muted, personal, activity) ?: return@mapNotNull null
            if (target.message > before.through) row.alertPreview(target, details, push = false)?.let { previews[target] = it }
            target
        }
    }
    val next = before.advance(latest, check(ids, false) + check(words, true))
    return next.copy(previews = previews)
}
