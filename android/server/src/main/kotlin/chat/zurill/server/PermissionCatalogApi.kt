package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

// Registration supplies the three disjoint sets of visible channels, including private
// channels with metadata access only. Fetch rules, memberships and the actor together.
internal suspend fun Api.permissionCatalog(self: Long): PermissionCatalog {
    val data = post("register", mapOf("event_types" to "[]", "include_subscribers" to "false",
        "fetch_event_types" to """["realm","realm_user","realm_user_groups","subscription"]"""))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        return withContext(Dispatchers.Default) {
            try { data.permissionCatalog(self) } catch (_: IllegalArgumentException) { throw ChatFailure(Problem.Server) }
        }
    } finally { releaseQueue(queue) }
}

internal fun JsonObject.permissionCatalog(self: Long): PermissionCatalog {
    fun invalid(): Nothing = throw ChatFailure(Problem.Server)
    fun integer(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: invalid()
    val level = integer("zulip_feature_level")
    if (level < 326 || get("user_id") != JsonPrimitive(self)) throw ChatFailure(Problem.Forbidden)
    val plan = integer("realm_plan_type")
    val metadata = get("server_supported_permission_settings") as? JsonObject ?: invalid()
    val rules = organizationRules(level, plan) ?: invalid()
    val settings = Change.GroupSettings(rules.values[OrganizationRule.CreateGroups], rules.values[OrganizationRule.ManageGroups],
        metadata.groupRules(), metadata.channelRules().filterKeys { level >= it.level }, rules.values[OrganizationRule.DeletePolicy])
    fun rows(key: String) = get(key) as? JsonArray ?: invalid()
    val users = rows("realm_users").map { row ->
        val user = json.decodeFromJsonElement<User>(row)
        if (row.jsonObject["user_id"] != JsonPrimitive(user.id)) invalid()
        if (user.id == self && (row.jsonObject["is_bot"] != JsonPrimitive(false) || row.jsonObject["role"] != JsonPrimitive(user.role))) invalid()
        user.entry().copy(botEmail = null, botAvatar = null)
    }
    // The usual display decoder tolerates incomplete grants. Never use a partial
    // list as the old value of a destructive edit or as evidence of authority.
    fun JsonObject.checkGrants(fields: List<String>) {
        if (fields.any { it in this && get(it).grant() == null }) invalid()
    }
    val groupFields = GroupRule.entries.map { it.field }
    val groups = rows("realm_user_groups").map { row ->
        val data = row as? JsonObject ?: invalid()
        data.checkGrants(groupFields)
        val wire = json.decodeFromJsonElement<GroupWire>(data)
        fun validIds(key: String, ids: Set<Long>): Boolean {
            val array = data[key] as? JsonArray ?: return false
            return array.size == ids.size && array.all { it is JsonPrimitive && !it.isString && (it.longOrNull ?: 0) > 0 }
        }
        if (data["id"] != JsonPrimitive(wire.id) || data["is_system_group"] != JsonPrimitive(wire.system) ||
            !validIds("members", wire.members) || !validIds("direct_subgroup_ids", wire.subgroups)) invalid()
        wire.group()
    }
    val fields = ChannelRule.entries.map { it.field }
    val joined = mutableSetOf<Long>()
    val channels = buildList {
        for (key in listOf("subscriptions", "unsubscribed", "never_subscribed")) for (row in rows(key)) {
            val data = row as? JsonObject ?: invalid()
            if (data["is_archived"] == JsonPrimitive(true)) continue
            data.checkGrants(fields)
            val stream = json.decodeFromJsonElement<Stream>(data)
            if (data["stream_id"] != JsonPrimitive(stream.id) || data["is_archived"] != JsonPrimitive(false) ||
                data["invite_only"] != JsonPrimitive(stream.private) || data["is_web_public"] != JsonPrimitive(stream.webPublic) ||
                data["history_public_to_subscribers"] != JsonPrimitive(stream.sharedHistory)) invalid()
            if (key == "subscriptions") joined.add(stream.id)
            add(stream.info())
        }
    }
    return PermissionCatalog(level, plan, rules, settings, groups, users, channels, joined)
}
