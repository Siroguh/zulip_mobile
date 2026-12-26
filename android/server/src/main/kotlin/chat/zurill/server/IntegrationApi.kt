package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl

private val identifier = Regex("[a-z0-9][a-z0-9_-]*")
private val reserved = setOf("api_key", "stream", "topic", "only_events", "channels_map_to_topics")

internal fun JsonObject.integrations(): List<Integration> {
    val items = this["realm_incoming_webhook_bots"] as? JsonArray ?: throw ChatFailure(Problem.Server)
    return items.filterIsInstance<JsonObject>().mapNotNull { item ->
        val name = item.string("name")?.takeIf(identifier::matches) ?: return@mapNotNull null
        val events = (item["all_event_types"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.takeIf { value -> value.isString && value.content.isNotBlank() }?.content
        }.distinct().sorted()
        val options = (item["url_options"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().mapNotNull option@{ entry ->
            val key = entry.string("key")?.takeIf { identifier.matches(it) && it !in reserved } ?: return@option null
            val field = when (key) {
                "branches" -> IntegrationField.Branches
                "mapping" -> IntegrationField.Mapping
                else -> when (entry.string("input_type") ?: entry.string("validator")) {
                    "check_bool", "checkbox" -> IntegrationField.Check
                    "checkbox_enabled" -> IntegrationField.Checked
                    "check_string", "text" -> IntegrationField.Text
                    else -> return@option null
                }
            }
            IntegrationOption(key, entry.string("label")?.takeIf { it.isNotBlank() } ?: key, field)
        }.distinctBy { it.key }
        Integration(name, item.string("display_name")?.takeIf { it.isNotBlank() } ?: name, events, options)
    }.distinctBy { it.name }.sortedBy { it.label.lowercase() }
}

/** Load the catalog only on demand, together with the permissions for the destination picker. */
internal suspend fun Api.integrations(me: Long, bot: OrganizationUser): IntegrationCatalog {
    val data = post("register", mapOf("event_types" to "[]", "include_subscribers" to "false",
        "fetch_event_types" to """["realm_incoming_webhook_bots","realm","realm_user_groups","subscription"]"""))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        val groups = json.decodeFromJsonElement<List<GroupWire>>(data["realm_user_groups"] ?: throw ChatFailure(Problem.Server))
            .map { it.group() }.associateBy { it.id }
        val directory = GroupDirectory(groups, emptyList())
        val default = if (data.string("realm_topics_policy") == "allow_empty_topic") TopicPolicy.AllowEmpty else TopicPolicy.RequireName
        val limit = data.number("max_topic_length")?.takeIf { it in 1..Int.MAX_VALUE }?.toInt() ?: throw ChatFailure(Problem.Server)
        val subscriptions = data["subscriptions"] as? JsonArray ?: throw ChatFailure(Problem.Server)
        val channels = subscriptions.filterIsInstance<JsonObject>().mapNotNull { item ->
            val stream = json.decodeFromJsonElement<Stream>(item)
            if (stream.archived) return@mapNotNull null
            val permission = item["can_send_message_group"]?.permission() ?: return@mapNotNull null
            val everyone = permission.groups.any { id -> groups[id]?.let { it.system && it.name == "role:everyone" } == true }
            if (!everyone && (!directory.allows(permission, me) || !directory.allows(permission, bot.person.id) &&
                    bot.botOwner?.let { directory.allows(permission, it) } != true)) return@mapNotNull null
            val topics = stream.info().topics
            IntegrationChannel(stream.channel(), if (topics == TopicPolicy.Inherit) default else topics)
        }.sortedBy { it.channel.name.lowercase() }
        return IntegrationCatalog(data.integrations(), channels, limit)
    } catch (_: IllegalArgumentException) {
        throw ChatFailure(Problem.Server)
    } finally {
        releaseQueue(queue)
    }
}

/** Construct locally. Never issue an HTTP request with an integration URL. */
internal fun IntegrationForm.url(origin: String, key: BotKey): String {
    if (!identifier.matches(integration.name)) throw ChatFailure(Problem.Server)
    val builder = origin.toHttpUrl().newBuilder().addPathSegments("api/v1/external/${integration.name}")
        .addQueryParameter("api_key", key.value)
    if (mapping) builder.addQueryParameter("mapping", "channels")
    else channel?.let { builder.addQueryParameter("stream", it.channel.id.toString()) }
    when (mode) {
        IntegrationTopic.Single -> builder.addQueryParameter("topic", topic.trim())
        IntegrationTopic.SlackChannels -> builder.addQueryParameter("channels_map_to_topics", "1")
        IntegrationTopic.Automatic -> Unit
    }
    events?.let { builder.addQueryParameter("only_events", json.encodeToString(it.sorted())) }
    for (option in integration.options) {
        if (option.key in reserved) throw ChatFailure(Problem.Server)
        val value = values[option.key]
        val parameter = when (option.field) {
            IntegrationField.Mapping -> null
            IntegrationField.Branches -> if (branches.isEmpty()) null else branches.distinct().joinToString(",")
            IntegrationField.Text -> value?.takeIf { it.isNotBlank() }
            IntegrationField.Check -> value?.takeIf { it == "true" }
            IntegrationField.Checked -> (value == "true").toString()
        }
        if (parameter != null) builder.addQueryParameter(option.key, parameter)
    }
    return builder.build().toString()
}
