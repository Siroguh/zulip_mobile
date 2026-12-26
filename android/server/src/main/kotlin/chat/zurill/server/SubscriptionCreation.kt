package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.*

private fun invalid(): Nothing = throw ChatFailure(Problem.Server)
private fun denied(): Nothing = throw ChatFailure(Problem.Forbidden)
private fun JsonObject.rows(key: String) = this[key] as? JsonArray ?: invalid()
private fun JsonObject.integer(key: String) = (this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private class CreationSnapshot(val choices: ChannelChoices, val subscriber: String, val ids: Set<Long>, val taken: Boolean)

// Before each group setting existed, realm_user supplied the effective permission for this
// account. The deprecated numeric realm policies can overstate access after the transition.
private fun JsonObject.creationSnapshot(actor: User, level: Int, requested: String?): CreationSnapshot {
    requireApplied()
    if (integer("zulip_feature_level") != level || level < 280 && get("user_id") != JsonPrimitive(actor.id)) denied()
    val groups = mutableMapOf<Long, UserGroup>()
    if (level >= 264) for (row in rows("realm_user_groups")) {
        val group = row as? JsonObject ?: invalid()
        val id = group["id"].permissionId() ?: invalid()
        if (id in groups) invalid()
        groups[id] = UserGroup(id, "", "", group["members"].permissionIds() ?: invalid(),
            group["direct_subgroup_ids"].permissionIds() ?: invalid(),
            inactive = group["deactivated"]?.let { it != JsonPrimitive(false) } == true)
    }
    val directory = GroupDirectory(groups, emptyList())
    fun allowed(key: String) = get("realm_$key").grant()?.let { directory.allows(it, actor.id) } == true
    fun canCreate(type: String, since: Int) = if (level >= since) allowed("can_create_${type}_channel_group")
        else get("can_create_${type}_streams") == JsonPrimitive(true)
    val plan = integer("realm_plan_type") ?: 0
    val role = userRole(actor.role, actor.bot)
    val admin = role == UserRole.Administrator || role == UserRole.Owner
    val webEnabled = plan in webPublicPlans && get("server_web_public_streams_enabled") == JsonPrimitive(true) &&
        get("realm_enable_spectator_access") == JsonPrimitive(true)
    val access = buildList {
        if (role in setOf(UserRole.Guest, UserRole.Unknown, UserRole.Bot)) return@buildList
        if (canCreate("public", 264)) add(ChannelAccess.Organization)
        if (canCreate("private", 266)) add(ChannelAccess.Private)
        if (ChannelAccess.Organization in this && webEnabled && canCreate("web_public", 280)) add(ChannelAccess.Web)
    }
    val choices = ChannelChoices(access, admin, level >= 392 && (admin || allowed("can_set_topics_policy_group")),
        integer("max_stream_name_length")?.takeIf { it > 0 } ?: invalid(),
        integer("max_stream_description_length")?.takeIf { it > 0 } ?: invalid(), false,
        integer("realm_message_retention_days")?.let { retentionPolicy(it, plan, level) }?.takeIf { it.customizable && role == UserRole.Owner },
        announcementChannel = get("realm_new_stream_announcements_stream_id").permissionId(), subscriptionLevel = level)
    val subscriber = if (level >= 289) actor.id.toString() else actor.email?.takeIf { it.isNotBlank() } ?: invalid()
    val ids = mutableSetOf<Long>()
    var taken = false
    val normalized = requested?.lowercase()
    if (requested != null) for (key in listOf("subscriptions", "unsubscribed", "never_subscribed")) for (row in rows(key)) {
        val channel = row as? JsonObject ?: invalid()
        val id = channel["stream_id"].permissionId() ?: invalid()
        val name = (channel["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()
        if (name.isBlank() || !ids.add(id)) invalid()
        if (name.equals(requested, ignoreCase = true) || name.lowercase() == normalized) taken = true
    }
    return CreationSnapshot(choices, subscriber, ids, taken)
}

private suspend fun Api.creationSnapshot(me: Long, level: Int, requested: String? = null): CreationSnapshot {
    if (level !in subscriptionCreationLevels || featureLevel != level) denied()
    val actor = verifyUser(me)
    if (actor.botFlag != false || actor.imported) denied()
    val types = buildList {
        add("realm")
        if (level >= 264) add("realm_user_groups")
        if (level < 280) add("realm_user")
        if (requested != null) add("subscription")
    }
    val data = post("register", buildMap {
        put("event_types", "[]")
        put("fetch_event_types", json.encodeToString(types))
        put("include_subscribers", "false")
        if (requested != null && level >= 315) {
            put("client_capabilities", clientCapabilities("archived_channels", notificationSettingsNull = false))
        }
    })
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: invalid()
    try {
        return withContext(Dispatchers.Default) {
            try { data.creationSnapshot(actor, level, requested) } catch (_: IllegalArgumentException) { invalid() }
        }
    } finally { releaseQueue(queue) }
}

internal suspend fun Api.subscriptionCreationChoices(me: Long, level: Int) = creationSnapshot(me, level).choices

private fun NewChannel.subscriptionFields() = buildMap {
    // Omit principals: this operation can only affect the caller, even in a name race.
    put("subscriptions", json.encodeToString(listOf(mapOf("name" to name, "description" to description))))
    put("invite_only", private.toString())
    if (private) put("history_public_to_subscribers", sharedHistory.toString())
    else {
        if (announce) put("announce", "true")
        if (access == ChannelAccess.Web) put("is_web_public", "true")
        if (defaultChannel) put("is_default_stream", "true")
    }
    folder?.let { put("folder_id", it.toString()) }
    // The historical subscription handler takes Json[TopicsPolicy].
    if (topics != TopicPolicy.Inherit) put("topics_policy", json.encodeToString(topics.wire))
    if (retention != MessageRetention.Inherit) put("message_retention_days", retention.wire)
}

internal suspend fun Api.createViaSubscription(me: Long, input: NewChannel, reviewed: ChannelChoices, beginWrite: () -> Unit): Subscription? {
    val level = reviewed.subscriptionLevel ?: denied()
    if (!reviewed.valid(input) || input.name != input.name.trim()) denied()
    val snapshot = creationSnapshot(me, level, input.name)
    currentCoroutineContext().ensureActive()
    if (featureLevel != level || snapshot.choices != reviewed) denied()
    if (snapshot.taken) return null
    val fields = input.subscriptionFields()
    beginWrite()
    val reply = post("users/me/subscriptions", fields)
    reply.requireApplied()
    val expected = buildJsonObject { put(snapshot.subscriber, buildJsonArray { add(input.name) }) }
    if (reply["subscribed"] != expected || reply["already_subscribed"] != JsonObject(emptyMap()) || "unauthorized" in reply ||
        input.announce && level >= 397 && reply["new_subscription_messages_sent"] != JsonPrimitive(true)) invalid()
    // The receipt identifies a new subscription. Also verify the actual channel before
    // opening it. On any failure the workspace refreshes membership without navigating.
    val after = get<JsonObject>("users/me/subscriptions")
    val joined = withContext(Dispatchers.Default) {
        after.requireApplied()
        val rows = after.rows("subscriptions")
        val row = rows.singleOrNull { (it as? JsonObject)?.string("name")?.equals(input.name, true) == true } as? JsonObject ?: invalid()
        val id = row["stream_id"].permissionId() ?: invalid()
        if (id in snapshot.ids || rows.count { (it as? JsonObject)?.get("stream_id") == JsonPrimitive(id) } != 1 ||
            row["creator_id"] != JsonPrimitive(me) || row["name"] != JsonPrimitive(input.name) ||
            row["description"] != JsonPrimitive(input.description) || row["invite_only"] != JsonPrimitive(input.private) ||
            row["is_web_public"] != JsonPrimitive(input.access == ChannelAccess.Web) ||
            row["history_public_to_subscribers"] != JsonPrimitive(!input.private || input.sharedHistory) ||
            level >= 315 && row["is_archived"] != JsonPrimitive(false) ||
            level >= 392 && row["topics_policy"] != JsonPrimitive(input.topics.wire)) invalid()
        try {
            val stream = json.decodeFromJsonElement<Stream>(row)
            if (stream.archived || stream.folder != input.folder || retention(stream.retentionDays) != input.retention) invalid()
            stream.subscription()
        } catch (_: IllegalArgumentException) { invalid() }
    }
    // The subscriptions list doesn't report default membership for new users.
    if (input.defaultChannel) {
        val defaults = get<JsonObject>("streams", mapOf("include_default" to "true", "include_public" to "false"))
        defaults.requireApplied()
        val row = defaults.rows("streams").singleOrNull {
            (it as? JsonObject)?.get("stream_id") == JsonPrimitive(joined.channel.id)
        } as? JsonObject ?: invalid()
        if (row["is_default"] != JsonPrimitive(true) || row["name"] != JsonPrimitive(input.name)) invalid()
    }
    return joined
}
