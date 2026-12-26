package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

private const val path = "realm/profile_fields"

internal fun JsonElement.externalAccountPatterns() = Change.ExternalAccounts(buildMap {
    for ((key, entry) in (this@externalAccountPatterns as? JsonObject).orEmpty()) {
        if (key.isBlank() || key == "custom" || entry !is JsonObject) continue
        val pattern = entry["url_pattern"] as? JsonPrimitive ?: continue
        if (pattern.isString && pattern.content.isNotBlank()) put(key, pattern.content)
    }
})

internal fun JsonObject.externalProviders() = buildMap {
    val providers = this@externalProviders["realm_default_external_accounts"] as? JsonObject ?: return@buildMap
    for ((key, value) in providers) {
        if (key.isBlank() || key == "custom" || value !is JsonObject) continue
        val name = value.string("name")?.takeUnless { it.isBlank() } ?: continue
        put(key, ExternalProvider(name, value.string("hint").orEmpty()))
    }
}

internal fun FieldDefinition.customField(): CustomField {
    // Incomplete data must never become an editable dropdown with silently missing keys.
    val details = if (kind == FieldKind.Choice || kind == FieldKind.External)
        runCatching { json.parseToJsonElement(data).jsonObject }.getOrNull() else null
    val options = options()
    val subtype = (details?.get("subtype") as? JsonPrimitive)?.takeIf { it.isString }?.content
    val supported = when (kind) {
        FieldKind.Choice -> !details.isNullOrEmpty() && options.size == details.size && details.values.all { row ->
            row is JsonObject && row.keys == setOf("text", "order") && row.number("order") != null &&
                (row["text"] as? JsonPrimitive)?.isString == true
        }
        FieldKind.External -> !subtype.isNullOrBlank() && details.keys.all { it == "subtype" || it == "url_pattern" } &&
            ("url_pattern" !in details || (details["url_pattern"] as? JsonPrimitive)?.isString == true)
        else -> true
    }
    return CustomField(id, FieldSpec(if (supported) kind else FieldKind.Unknown, name, hint, required, editable, summary, searchable,
        options.map { FieldChoice(it.key, it.value) }, subtype?.takeUnless { it == "custom" }, details?.string("url_pattern").orEmpty()))
}

internal fun FieldSpec.configuration() = buildJsonObject {
    if (kind == FieldKind.Choice) choices.forEachIndexed { index, choice ->
        putJsonObject(choice.key) {
            put("text", choice.text)
            put("order", index.toString())
        }
    }
    if (kind == FieldKind.External) {
        put("subtype", provider ?: "custom")
        if (pattern.isNotEmpty()) put("url_pattern", pattern)
    }
}.toString()

private fun FieldChange.Write.parameters(level: Int) = buildMap {
    val before = original?.spec
    val full = before != null && level < 252
    if (before == null) put("field_type", (spec.kind.ordinal + 1).toString())
    if (full || spec.provider == null && spec.name != before?.name) put("name", spec.name)
    if (full || spec.provider == null && spec.hint != before?.hint.orEmpty()) put("hint", spec.hint)
    if (full || spec.kind in setOf(FieldKind.External, FieldKind.Choice) && spec.configuration() != before?.configuration())
        put("field_data", spec.configuration())
    if (level >= 146 && (full || spec.summary != (before?.summary ?: false))) put("display_in_profile_summary", spec.summary.toString())
    if (level >= 244 && (full || spec.required != (before?.required ?: false))) put("required", spec.required.toString())
    if (level >= 296 && spec.editable != (before?.editable ?: true)) put("editable_by_user", spec.editable.toString())
    if (level >= 455 && spec.matching != (before?.matching ?: false)) put("use_for_user_matching", spec.matching.toString())
}

internal suspend fun Api.customFields() = get<ProfileFields>(path).fields.sortedBy { it.order }.map { it.customField() }

internal suspend fun Api.changeCustomFields(change: FieldChange, level: Int): Long? {
    val result = when (change) {
        is FieldChange.Write -> {
            val id = change.original?.id
            val params = change.parameters(level)
            require(params.isNotEmpty())
            if (id == null) post(path, params) else form<JsonObject>("PATCH", "$path/$id", params)
        }
        is FieldChange.Delete -> form<JsonObject>("DELETE", "$path/${change.field.id}", emptyMap())
        is FieldChange.Reorder -> form<JsonObject>("PATCH", path, mapOf("order" to json.encodeToString(change.ids)))
    }
    result.requireApplied()
    if (change is FieldChange.Write && change.original == null)
        return result.number("id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
    return null
}
