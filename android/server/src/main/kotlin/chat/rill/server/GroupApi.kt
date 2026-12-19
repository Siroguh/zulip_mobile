package chat.rill.server

import chat.rill.core.*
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

internal class GroupApi(private val api: Api) : GroupClient {
    override suspend fun groups() = api.get<GroupList>("user_groups", mapOf("include_deactivated_groups" to "true"))
        .groups.map(GroupWire::group)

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
            })
            return created.number("group_id") ?: throw ChatFailure(Problem.Server)
        }
        require(original != null && original.id == group.id && !original.system)
        val response = when (edit.action) {
            GroupAction.Create -> error("Already created")
            GroupAction.Edit -> api.form<JsonObject>("PATCH", path, buildMap {
                if (edit.name != original.name) put("name", edit.name)
                if (group.description != original.description) put("description", group.description)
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
