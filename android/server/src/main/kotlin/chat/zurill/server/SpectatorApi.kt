package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl

// Discovery advertises web-public access at 116. Anonymous registration is available
// in Zulip 6, and level 155 adds include_anchor=false for paging without duplicates.
internal const val SPECTATOR_LEVEL = 155

/** zerver/lib/rest.py permits anonymous web access only on /json, not /api/v1. */
internal class SpectatorApi(http: OkHttpClient, override val origin: String, private val level: Int) : SpectatorClient {
    private val api = Api(http, origin, null)
    private val base = origin.toHttpUrl()

    init {
        require(AccountPage.join(origin)?.origin == origin && level >= SPECTATOR_LEVEL)
    }

    override suspend fun channels(): List<Channel> = withContext(Dispatchers.IO) {
        // The anonymous register view needs Django CSRF protection. Take only the fresh
        // CSRF cookie from the web app, never a session cookie or any HTML/JavaScript.
        val headers = api.exchange(Request.Builder().url(base).head(), api.publicHttp).headers
        val csrf = Cookie.parseAll(base, headers).singleOrNull {
            it.name in setOf("__Host-csrftoken", "csrftoken") && it.hostOnly && it.secure && it.path == "/" &&
                it.expiresAt > System.currentTimeMillis() && csrfValue.matches(it.value)
        } ?: throw ChatFailure(Problem.Forbidden)
        val form = FormBody.Builder().add("event_types", "[\"subscription\"]")
            .add("client_gravatar", "false").add("include_subscribers", "false").build()
        val request = Request.Builder().url("$origin/json/register").post(OneShotBody(form))
            .header("Origin", origin).header("Referer", "$origin/")
            .header("Cookie", "${csrf.name}=${csrf.value}").header("X-CSRFToken", csrf.value)
        spectatorChannels(response(request), level)
    }

    private suspend fun response(request: Request.Builder): JsonObject =
        api.execute<JsonObject>(request.header("Cache-Control", "no-store"), api.publicHttp).also { it.requireApplied() }

    private fun query(path: String): HttpUrl.Builder = "$origin/json/$path".toHttpUrl().newBuilder().apply {
        if (level >= 334) addQueryParameter("allow_empty_topic_name", "true")
    }

    override suspend fun topics(channel: Channel): List<Topic> = withContext(Dispatchers.Default) {
        require(!channel.private && channel.id > 0)
        val data = response(Request.Builder().url(query("users/me/${channel.id}/topics").build()))
        val rows = json.decodeFromJsonElement<Topics>(data).topics
        if (rows.any { it.maxId <= 0 || it.name.isEmpty() && level < 334 } || rows.distinctBy { it.maxId }.size != rows.size ||
            rows.distinctBy { it.name.lowercase() }.size != rows.size) throw ChatFailure(Problem.Server)
        rows.map { Topic(it.name, it.maxId) }
    }

    override suspend fun messages(thread: Conversation.Thread, before: Long?): Page = withContext(Dispatchers.Default) {
        require(!thread.channel.private && thread.channel.id > 0 && (before == null || before > 0))
        val narrow = buildJsonArray {
            addJsonObject {
                put("operator", if (level >= 250) "channels" else "streams")
                put("operand", "web-public")
            }
            for (term in Feed.Chat(thread).narrow(visitor, level)) add(term)
        }
        val url = query("messages").addQueryParameter("narrow", narrow.toString())
            .addQueryParameter("anchor", before?.toString() ?: "newest")
            .addQueryParameter("num_before", "75").addQueryParameter("num_after", "0")
            .addQueryParameter("include_anchor", (before == null).toString())
            .addQueryParameter("apply_markdown", "true").build()
        val data = response(Request.Builder().url(url))
        if (data.getValue("messages").jsonArray.any { row ->
                val item = row.jsonObject
                (item["subject"] as? JsonPrimitive)?.isString != true ||
                    item["display_recipient"] != JsonPrimitive(thread.channel.name) || item["type"] != JsonPrimitive("stream")
            }) throw ChatFailure(Problem.Server)
        val result = json.decodeFromJsonElement<Messages>(data)
        if (result.messages.any { it.streamId != thread.channel.id || it.subject.lowercase() != thread.topic.lowercase() ||
                it.contentType != "text/html" }) throw ChatFailure(Problem.Server)
        result.page(visitor)
    }

    private companion object {
        val visitor = Person(0, "") // Zulip reserves ID zero for the anonymous viewer.
        val csrfValue = Regex("[a-zA-Z0-9]{32}([a-zA-Z0-9]{32})?")
    }
}

internal fun spectatorChannels(data: JsonObject, level: Int): List<Channel> {
    data.requireApplied()
    // The spectator snapshot never creates a queue or returns an authenticated identity.
    if (data["queue_id"] != JsonNull || data["zulip_feature_level"] != JsonPrimitive(level) ||
        data["user_id"] != null) throw ChatFailure(Problem.Forbidden)
    val rows = data.getValue("subscriptions").jsonArray.map { it.jsonObject }
    if (rows.distinctBy { it.number("stream_id") }.size != rows.size) throw ChatFailure(Problem.Server)
    return rows.mapNotNull { item ->
        val id = (item["stream_id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
            ?: return@mapNotNull null
        val name = (item["name"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
            ?: return@mapNotNull null
        if (item["is_web_public"] != JsonPrimitive(true) || item["invite_only"] != JsonPrimitive(false) ||
            item["history_public_to_subscribers"] != JsonPrimitive(true) ||
            (level >= 315 || "is_archived" in item) && item["is_archived"] != JsonPrimitive(false)) return@mapNotNull null
        Channel(id, name)
    }
}
