package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class GroupList(@SerialName("user_groups") val groups: List<GroupWire>)
@Serializable internal data class GroupWire(
    val id: Long, val name: String, val description: String, val members: Set<Long>,
    @SerialName("direct_subgroup_ids") val subgroups: Set<Long> = emptySet(),
    @SerialName("is_system_group") val system: Boolean = false,
    val deactivated: Boolean = false,
    @SerialName("can_mention_group") val mention: JsonElement? = null,
    @SerialName("can_manage_group") val manage: JsonElement? = null,
    @SerialName("can_add_members_group") val add: JsonElement? = null,
    @SerialName("can_remove_members_group") val remove: JsonElement? = null,
    @SerialName("can_join_group") val join: JsonElement? = null,
    @SerialName("can_leave_group") val leave: JsonElement? = null,
) {
    fun group() = UserGroup(id, name, description, members, subgroups, system, deactivated, mention?.permission(),
        GroupPermissions(manage?.permission(), add?.permission(), remove?.permission(), join?.permission(), leave?.permission()))
}

internal fun JsonElement.permission(): GroupPermission {
    fun ids(key: String) = (this as? JsonObject)?.get(key)?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.longOrNull }.toSet()
    val id = (this as? JsonPrimitive)?.longOrNull
    return if (id != null) GroupPermission(emptySet(), setOf(id)) else GroupPermission(ids("direct_members"), ids("direct_subgroups"))
}

internal val GroupRule.field get() = when (this) {
    GroupRule.Manage -> "can_manage_group"
    GroupRule.Add -> "can_add_members_group"
    GroupRule.Remove -> "can_remove_members_group"
    GroupRule.Join -> "can_join_group"
    GroupRule.Leave -> "can_leave_group"
    GroupRule.Mention -> "can_mention_group"
}

internal val ChannelRule.field get() = when (this) {
    ChannelRule.Post -> "can_send_message_group"
    ChannelRule.CreateTopic -> "can_create_topic_group"
    ChannelRule.Administer -> "can_administer_channel_group"
    ChannelRule.Add -> "can_add_subscribers_group"
    ChannelRule.Remove -> "can_remove_subscribers_group"
    ChannelRule.Subscribe -> "can_subscribe_group"
    ChannelRule.MoveWithin -> "can_move_messages_within_channel_group"
    ChannelRule.MoveAcross -> "can_move_messages_out_of_channel_group"
    ChannelRule.Resolve -> "can_resolve_topics_group"
    ChannelRule.DeleteOwn -> "can_delete_own_message_group"
    ChannelRule.DeleteAny -> "can_delete_any_message_group"
}

internal fun JsonObject.groupRules() = rules("group", GroupRule.entries) { it.field }
internal fun JsonObject.channelRules() = rules("stream", ChannelRule.entries) { it.field }

internal fun <T> JsonObject.rules(section: String, rules: List<T>, field: (T) -> String): Map<T, PermissionOptions> = buildMap {
    val options = this@rules[section] as? JsonObject ?: return@buildMap
    for (rule in rules) {
        val config = options[field(rule)] as? JsonObject ?: continue
        fun flag(name: String) = (config[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
        val roles = config["allowed_system_groups"] as? JsonArray ?: continue
        if (roles.any { it !is JsonPrimitive || !it.isString || it.content.isBlank() }) continue
        val default = (config["default_group_name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() } ?: continue
        put(rule, PermissionOptions(flag("require_system_group") ?: continue, flag("allow_everyone_group") ?: continue,
            flag("allow_internet_group") ?: continue, flag("allow_nobody_group") ?: continue,
            roles.map { it.jsonPrimitive.content }.toSet(), default.content))
    }
}

internal fun GroupPermission.wire(): JsonElement {
    if (users.isEmpty() && groups.size == 1) return JsonPrimitive(groups.single())
    return buildJsonObject {
        put("direct_members", json.encodeToJsonElement(users))
        put("direct_subgroups", json.encodeToJsonElement(groups))
    }
}

private fun GroupEdit.permissionChanges(): Map<String, String> = buildMap {
    for (rule in changedRules) {
        val updated = requireNotNull(input.permission(rule)).wire()
        val before = original?.permission(rule)
        val value = if (original == null) updated else buildJsonObject {
            put("new", updated)
            put("old", requireNotNull(before).wire())
        }
        put(rule.field, value.toString())
    }
}

internal class GroupApi(private val api: Api) : GroupClient {
    override suspend fun groups() = api.get<GroupList>("user_groups", mapOf("include_deactivated_groups" to "true"))
        .groups.map(GroupWire::group)

    // GET user_groups excludes guests. Request only membership data and never poll this queue.
    override suspend fun permissionGroups(): List<UserGroup> {
        val data = api.post("register", mapOf("event_types" to "[]", "include_subscribers" to "false",
            "fetch_event_types" to """["realm_user_groups"]"""))
        val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
        try {
            val groups = json.decodeFromJsonElement<List<GroupWire>>(data["realm_user_groups"] ?: throw ChatFailure(Problem.Server))
            if (groups.any { it.id <= 0 } || groups.distinctBy { it.id }.size != groups.size) throw ChatFailure(Problem.Server)
            return groups.filterNot { it.deactivated }.map(GroupWire::group)
        } finally {
            api.releaseQueue(queue)
        }
    }

    override suspend fun saveGroup(edit: GroupEdit): Long {
        val group = edit.input
        val path = "user_groups/${group.id}"
        val original = edit.original
        if (edit.action == GroupAction.Create) {
            val created = api.post("user_groups/create", buildMap {
                put("name", edit.name)
                put("description", group.description)
                put("members", json.encodeToString(group.members))
                if (group.subgroups.isNotEmpty()) put("subgroups", json.encodeToString(group.subgroups))
                putAll(edit.permissionChanges())
            })
            return created.number("group_id") ?: throw ChatFailure(Problem.Server)
        }
        require(original != null && original.id == group.id && !original.system)
        val response = when (edit.action) {
            GroupAction.Create -> error("Already created")
            GroupAction.Edit -> api.form<JsonObject>("PATCH", path, buildMap {
                if (edit.name != original.name) put("name", edit.name)
                if (group.description != original.description) put("description", group.description)
                putAll(edit.permissionChanges())
            })
            GroupAction.Deactivate -> api.post("$path/deactivate", emptyMap())
            GroupAction.Reactivate -> api.form<JsonObject>("PATCH", path, mapOf("deactivated" to "false"))
            GroupAction.Members, GroupAction.Join, GroupAction.Leave -> {
                val onlyGroups = group.members == original.members
                val endpoint = if (onlyGroups) "subgroups" else "members"
                val changes = buildMap {
                    fun delta(before: Set<Long>, after: Set<Long>, suffix: String) {
                        if (!before.containsAll(after)) put("add$suffix", json.encodeToString(after - before))
                        if (!after.containsAll(before)) put("delete$suffix", json.encodeToString(before - after))
                    }
                    delta(original.members, group.members, "")
                    delta(original.subgroups, group.subgroups, if (onlyGroups) "" else "_subgroups")
                }
                api.post("$path/$endpoint", changes)
            }
        }
        if (!response["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
        return group.id
    }
}
