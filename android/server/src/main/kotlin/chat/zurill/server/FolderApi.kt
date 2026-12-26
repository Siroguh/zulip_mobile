package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal data class FolderWire(
    val id: Long, val name: String, val description: String, val order: Int = 0,
    @SerialName("is_archived") val archived: Boolean,
    @SerialName("rendered_description") val rendered: String = "",
)

internal fun List<FolderWire>.ordered() = sortedBy { it.order }.map { ChannelFolder(it.id, it.name, it.description, it.archived, it.rendered) }
@Serializable internal data class FolderList(@SerialName("channel_folders") val items: List<FolderWire>)

internal class FolderApi(private val api: Api) : FolderClient {
    override suspend fun folders() = api.get<FolderList>("channel_folders", mapOf("include_archived" to "true")).items.ordered()
    override suspend fun folderAdmin() = api.get<JsonObject>("users/me").number("role") in setOf(100L, 200L)

    override suspend fun createFolder(name: String, description: String) = api.post("channel_folders/create",
        mapOf("name" to name, "description" to description)).number("channel_folder_id") ?: throw ChatFailure(Problem.Server)

    override suspend fun updateFolder(before: ChannelFolder, after: ChannelFolder) {
        require(before.id == after.id)
        patch("channel_folders/${before.id}", buildMap {
            if (before.name != after.name) put("name", after.name)
            if (before.description != after.description) put("description", after.description)
            if (before.archived != after.archived) put("is_archived", after.archived.toString())
        })
    }

    override suspend fun orderFolders(ids: List<Long>) = patch("channel_folders", mapOf("order" to json.encodeToString(ids)))

    private suspend fun patch(path: String, values: Map<String, String>) {
        val result = api.form<JsonObject>("PATCH", path, values)
        if (!result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
    }
}
