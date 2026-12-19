package chat.rill.server

import chat.rill.core.*
import kotlinx.serialization.json.*
import okhttp3.MultipartBody
import okhttp3.Request

internal class EmojiApi(private val api: Api) : EmojiClient {
    override suspend fun customEmoji() = (api.get<JsonObject>("realm/emoji")["emoji"] as? JsonObject)?.customEmoji()
        ?: throw ChatFailure(Problem.Server)

    override suspend fun currentRole() = api.get<ProfileUser>("users/me").profile(emptyList(), emptyMap()).role

    override suspend fun uploadEmoji(name: String, file: Upload) {
        require(validEmojiName(name))
        val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("filename", file.name, StreamBody(file)).build()
        api.execute<JsonObject>(Request.Builder().url(api.base + "realm/emoji/$name").post(multipart))
    }

    override suspend fun deactivateEmoji(name: String) {
        require(validEmojiName(name))
        api.form<JsonObject>("DELETE", "realm/emoji/$name", emptyMap())
    }
}

internal fun emojiPolicy(group: JsonElement?, legacy: Int?, adminsOnly: Boolean?): Change.EmojiPolicy? {
    if (group != null) return Change.EmojiPolicy(group.permission())
    val policy = when (legacy) {
        1 -> LegacyEmojiPolicy.Members
        2 -> LegacyEmojiPolicy.Admins
        3 -> LegacyEmojiPolicy.FullMembers
        4 -> LegacyEmojiPolicy.Moderators
        else -> if (adminsOnly == null) return null else if (adminsOnly) LegacyEmojiPolicy.Admins else LegacyEmojiPolicy.Members
    }
    return Change.EmojiPolicy(legacy = policy)
}

internal fun JsonObject.customEmoji(): Map<String, CustomEmoji> = buildMap {
    for ((id, item) in this@customEmoji) {
        val row = item as? JsonObject ?: continue
        if (row.string("id") != id || id.toLongOrNull() == null) continue
        val name = row.string("name") ?: continue
        val source = row.string("source_url") ?: continue
        val inactive = (row["deactivated"] as? JsonPrimitive)?.booleanOrNull ?: continue
        put(id, CustomEmoji(id, name, source, row.string("still_url"), inactive, row.number("author_id")))
    }
}

/** An event batch can deactivate an image and immediately reuse its name. Apply it in wire order. */
internal fun Map<String, CustomEmoji>.updatedEmoji(events: List<JsonObject>): Map<String, CustomEmoji> {
    val result = toMutableMap()
    for (event in events) {
        when (event.string("op")) {
            "update" -> {
                val snapshot = event["realm_emoji"] as? JsonObject ?: continue
                result.clear()
                result.putAll(snapshot.customEmoji())
            }
            "add" -> {
                val item = event["emoji"] as? JsonObject ?: continue
                val id = item.string("id") ?: continue
                result.putAll(JsonObject(mapOf(id to item)).customEmoji())
            }
            "update_one" -> {
                val id = event.string("emoji_id") ?: continue
                val item = result[id] ?: continue
                val data = event["data"] as? JsonObject ?: continue
                val inactive = (data["deactivated"] as? JsonPrimitive)?.booleanOrNull ?: continue
                result[id] = item.copy(inactive = inactive)
            }
        }
    }
    return result
}
