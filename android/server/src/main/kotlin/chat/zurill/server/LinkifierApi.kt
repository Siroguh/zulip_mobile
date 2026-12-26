package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.decodeFromJsonElement

// Incompatible rules should disable local suggestions, never break message delivery.
internal fun JsonElement?.linkifierChange(): Change.Linkifiers {
    val items = try {
        if (this == null) emptyList() else LinkifierResponse(json.decodeFromJsonElement(this)).items()
    } catch (_: IllegalArgumentException) { emptyList() }
      catch (_: ChatFailure) { emptyList() }
    return Change.Linkifiers(items)
}

@Serializable
internal data class LinkifierResponse(val linkifiers: List<WireLinkifier>) {
    fun items(): List<Linkifier> {
        val seen = mutableSetOf<Long>()
        return linkifiers.map {
            if (it.id <= 0 || !seen.add(it.id) || it.pattern.isBlank() || it.url.isBlank()) throw ChatFailure(Problem.Server)
            Linkifier(it.id, LinkRule(it.pattern, it.url, it.example.orEmpty(), it.reverse.orEmpty(), it.alternatives))
        }
    }
}

@Serializable
internal data class WireLinkifier(
    val id: Long, val pattern: String, @SerialName("url_template") val url: String,
    @SerialName("example_input") val example: String? = null,
    @SerialName("reverse_template") val reverse: String? = null,
    @SerialName("alternative_url_templates") val alternatives: List<String> = emptyList(),
)

internal class LinkifierApi(private val api: Api) : LinkifierClient {
    override suspend fun linkifiers() = api.get<LinkifierResponse>("realm/linkifiers").items()

    override suspend fun changeLinkifiers(change: LinkifierChange, level: Int): Long? {
        val result: JsonObject = when (change) {
            is LinkifierChange.Write -> {
                val rule = change.rule
                if (!rule.supports(level)) throw ChatFailure(Problem.Server)
                val fields = buildMap {
                    put("pattern", rule.pattern)
                    put("url_template", rule.url)
                    if (level >= 471) {
                        if (change.id != null || rule.example.isNotEmpty()) put("example_input", rule.example)
                        if (change.id != null || rule.reverse.isNotEmpty()) put("reverse_template", rule.reverse)
                    }
                    if (level >= 478 && (change.id != null || rule.alternatives.isNotEmpty()))
                        put("alternative_url_templates", json.encodeToString(rule.alternatives))
                }
                if (change.id == null) api.post("realm/filters", fields)
                else api.form("PATCH", "realm/filters/${change.id}", fields)
            }
            is LinkifierChange.Remove -> api.form("DELETE", "realm/filters/${change.id}", emptyMap())
            is LinkifierChange.Order -> {
                if (level < 202) throw ChatFailure(Problem.Server)
                api.form("PATCH", "realm/linkifiers", mapOf("ordered_linkifier_ids" to json.encodeToString(change.ids)))
            }
        }
        result.requireApplied()
        if (change is LinkifierChange.Write && change.id == null)
            return result.number("id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
        return null
    }
}
