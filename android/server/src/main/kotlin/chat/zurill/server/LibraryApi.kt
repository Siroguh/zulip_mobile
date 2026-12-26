package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable private data class Drafts(val drafts: List<WireDraft>, val count: Int? = null)
@Serializable private data class WireDraft(
    val id: Long? = null, val type: String, val to: List<Long>, val topic: String, val content: String, val timestamp: Long,
)
@Serializable private data class Snippets(@SerialName("saved_snippets") val snippets: List<WireSnippet>)
@Serializable private data class WireSnippet(val id: Long, val title: String, val content: String)

internal data class Audience(val type: String, val ids: List<Long>, val topic: String)

/** Load the directory once per list, only for the recipient types present in it. */
internal suspend fun Api.resolve(targets: List<Audience>, me: Person): Map<Audience, Conversation?> {
    val channels = if (targets.any { it.type == "stream" })
        get<Subscriptions>("users/me/subscriptions").subscriptions.associate { it.id to it.channel() } else emptyMap()
    val people = if (targets.any { it.type == "private" })
        get<Members>("users").members.associate { it.id to it.person() } else emptyMap()
    return targets.associateWith { target ->
        when (target.type) {
            "stream" -> target.ids.singleOrNull()?.let { Conversation.Thread(channels[it] ?: Channel(it, "#$it"), target.topic) }
            "private" -> target.ids.takeIf { it.isNotEmpty() }?.let { ids ->
                Conversation.Direct.of(ids.map { people[it] ?: Person(it, "#$it") }, me)
            }
            "" -> null
            else -> throw ChatFailure(Problem.Server)
        }
    }
}

private fun SavedText.Draft.wire() = when (val target = to) {
    is Conversation.Thread -> WireDraft(type = "stream", to = listOf(target.channel.id), topic = target.topic, content = text, timestamp = timestamp)
    is Conversation.Direct -> WireDraft(type = "private", to = target.people.map { it.id }, topic = "", content = text, timestamp = timestamp)
    null -> WireDraft(type = "", to = emptyList(), topic = "", content = text, timestamp = timestamp)
}

private val CollectionKind.path get() = when (this) {
    CollectionKind.Drafts -> "drafts"
    CollectionKind.Snippets -> "saved_snippets"
}

internal class LibraryApi(private val api: Api, private val me: Person) : LibraryClient {
    private val features get() = SavedFeatures(api.featureLevel)

    override suspend fun draftSnapshot(): List<SavedText.Draft> {
        val result = api.get<Drafts>(CollectionKind.Drafts.path)
        require(result.count == result.drafts.size)
        val ids = mutableSetOf<Long>()
        return result.drafts.map { draft ->
            val id = requireNotNull(draft.id)
            require(id > 0 && ids.add(id) && draft.to.all { it > 0 })
            val target = when (draft.type) {
                "stream" -> Conversation.Thread(Channel(draft.to.single(), ""), draft.topic)
                "private" -> Conversation.Direct.of(draft.to.map { Person(it, "") }, me)
                "" -> null
                else -> throw ChatFailure(Problem.Server)
            }
            SavedText.Draft(id, draft.content, target, draft.timestamp)
        }
    }

    override suspend fun saved(kind: CollectionKind): List<SavedText> = when (kind) {
        CollectionKind.Drafts -> {
            val drafts = api.get<Drafts>(kind.path).drafts
            val targets = drafts.map { Audience(it.type, it.to, it.topic) }
            val resolved = api.resolve(targets, me)
            drafts.mapIndexed { index, draft ->
                SavedText.Draft(requireNotNull(draft.id), draft.content, resolved[targets[index]], draft.timestamp)
            }
        }
        CollectionKind.Snippets -> {
            if (!features.available(kind)) throw ChatFailure(Problem.Forbidden)
            api.get<Snippets>(kind.path).snippets.map { SavedText.Snippet(it.id, it.content, it.title) }
        }
    }

    override suspend fun save(entry: SavedText): Long {
        if (!features.editable(entry)) throw ChatFailure(Problem.Forbidden)
        val fields = when (entry) {
            is SavedText.Snippet -> mapOf("title" to entry.title, "content" to entry.text)
            is SavedText.Draft -> if (entry.id == null) mapOf("drafts" to json.encodeToString(listOf(entry.wire())))
                else mapOf("draft" to json.encodeToString(entry.wire()))
        }
        entry.id?.let {
            api.form<JsonObject>("PATCH", "${entry.kind.path}/$it", fields).requireApplied()
            return it
        }
        val result = api.post(entry.kind.path, fields)
        result.requireApplied()
        return when (entry) {
            is SavedText.Snippet -> result.getValue("saved_snippet_id").jsonPrimitive.long
            is SavedText.Draft -> result.getValue("ids").jsonArray.single().jsonPrimitive.long
        }
    }

    override suspend fun delete(kind: CollectionKind, id: Long) {
        if (!features.available(kind)) throw ChatFailure(Problem.Forbidden)
        api.form<JsonObject>("DELETE", "${kind.path}/$id", emptyMap()).requireApplied()
    }
}
