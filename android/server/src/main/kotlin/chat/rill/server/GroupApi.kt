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
) {
    fun group() = UserGroup(id, name, description, members, subgroups, system, deactivated, mention?.permission())
}

private fun JsonElement.permission(): GroupPermission {
    fun ids(key: String) = (this as? JsonObject)?.get(key)?.jsonArray.orEmpty().mapNotNull { it.jsonPrimitive.longOrNull }.toSet()
    val id = (this as? JsonPrimitive)?.longOrNull
    return if (id != null) GroupPermission(emptySet(), setOf(id)) else GroupPermission(ids("direct_members"), ids("direct_subgroups"))
}

internal class GroupApi(private val api: Api) : GroupClient {
    override suspend fun groups() = api.get<GroupList>("user_groups", mapOf("include_deactivated_groups" to "true"))
        .groups.map(GroupWire::group)
}
