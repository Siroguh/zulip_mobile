package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable internal data class GroupList(@SerialName("user_groups") val groups: List<GroupWire>)
@Serializable internal data class GroupWire(
    val id: Long, val name: String, val description: String, val members: Set<Long>,
    @SerialName("direct_subgroup_ids") val subgroups: Set<Long> = emptySet(),
    @SerialName("is_system_group") val system: Boolean = false,
    val deactivated: Boolean = false,
) {
    fun group() = UserGroup(id, name, description, members, subgroups, system, deactivated)
}

internal class GroupApi(private val api: Api) : GroupClient {
    override suspend fun groups() = api.get<GroupList>("user_groups", mapOf("include_deactivated_groups" to "true"))
        .groups.map(GroupWire::group)
}
