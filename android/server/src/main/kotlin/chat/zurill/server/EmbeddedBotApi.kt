package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

private val identifier = Regex("[a-zA-Z0-9_][a-zA-Z0-9_.-]*")

private fun JsonElement?.strings(): Map<String, String> {
    val data = this as? JsonObject ?: throw ChatFailure(Problem.Server)
    return data.mapValues { (key, value) ->
        if (!identifier.matches(key) || value !is JsonPrimitive || !value.isString) throw ChatFailure(Problem.Server)
        value.content
    }
}

/** The catalog is present even when creation is disabled. Only an installed service identifies an editable bot. */
internal fun JsonObject.embeddedSnapshot(id: Long): EmbeddedSnapshot? {
    val bots = this["realm_bots"] as? JsonArray ?: return null
    val matches = bots.filterIsInstance<JsonObject>().filter { it.number("user_id") == id }
    if (matches.isEmpty()) throw ChatFailure(Problem.Forbidden)
    val bot = matches.singleOrNull() ?: throw ChatFailure(Problem.Server)
    if (bot["user_id"] != JsonPrimitive(id) || "bot_type" in bot && bot["bot_type"] != JsonPrimitive(4) ||
        "is_active" in bot && bot["is_active"] != JsonPrimitive(true)) throw ChatFailure(Problem.DirectoryChanged)
    // Zulip returns [] for an embedded bot with no stored configuration, omitting even the service name.
    val services = bot["services"] as? JsonArray ?: return null
    if (services.isEmpty()) return null
    val service = services.singleOrNull() as? JsonObject ?: throw ChatFailure(Problem.Server)
    if (service.keys != setOf("service_name", "config_data")) throw ChatFailure(Problem.Server)
    val name = (service["service_name"] as? JsonPrimitive)?.takeIf { it.isString && identifier.matches(it.content) }?.content
        ?: throw ChatFailure(Problem.Server)
    val catalog = this["realm_embedded_bots"] as? JsonArray ?: return null
    val template = catalog.filterIsInstance<JsonObject>().singleOrNull { it["name"] == JsonPrimitive(name) } ?: return null
    val installed = service["config_data"].strings()
    // Installed data can contain obsolete or arbitrary keys. Only the advertised template supplies labels.
    val fields = template["config"].strings().keys.sorted()
    if (fields.isEmpty()) return null
    return EmbeddedSnapshot(id, EmbeddedOptions(name, fields), installed)
}

internal suspend fun Api.embeddedBot(id: Long): EmbeddedSnapshot? {
    if (id <= 0) throw ChatFailure(Problem.Forbidden)
    val snapshot = post("register", mapOf("event_types" to "[]", "fetch_event_types" to """["realm_bot","realm_embedded_bots"]"""))
    val queue = (snapshot["queue_id"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
        ?: throw ChatFailure(Problem.Server)
    try {
        snapshot.requireApplied()
        return snapshot.embeddedSnapshot(id)
    } finally {
        releaseQueue(queue)
    }
}

internal suspend fun Api.updateEmbeddedBot(before: EmbeddedSnapshot, field: String, value: String) {
    if (before.id <= 0 || !identifier.matches(field) || field !in before.options.fields || '\u0000' in value)
        throw ChatFailure(Problem.Forbidden)
    // do_update_bot_config_data upserts each supplied key. Neither a service switch nor deletion is supported.
    form<JsonObject>("PATCH", "bots/${before.id}", mapOf("config_data" to json.encodeToString(mapOf(field to value)))).requireApplied()
}
