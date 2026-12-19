package chat.rill.server

import chat.rill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class Account(val origin: String, val email: String, val key: String) {
    companion object {
        fun create(address: String, email: String, key: String): Account {
            val input = address.trim()
            val url = (if ("://" in input) input else "https://$input").toHttpUrlOrNull()
            if (url == null || !url.isHttps || url.username.isNotEmpty() || url.password.isNotEmpty() ||
                url.encodedPath != "/" || url.query != null || url.fragment != null || '@' in input || '\\' in input
            ) throw ChatFailure(Problem.Address)
            if ('@' !in email || ':' in email || key.isBlank()) throw ChatFailure(Problem.Credentials)
            return Account(url.toString().removeSuffix("/"), email.trim(), key.trim())
        }
    }
}

class Zulip(private val http: OkHttpClient = OkHttpClient()) {
    suspend fun connect(account: Account): ChatClient {
        val safe = Account.create(account.origin, account.email, account.key)
        return connect(safe, safe.origin)
    }

    internal suspend fun connect(account: Account, origin: String): ChatClient {
        val api = Api(http.newBuilder().followRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(25, TimeUnit.SECONDS).build(), origin, account)
        val me = api.get<User>("users/me").person()
        return ZulipClient(api, me, origin.removePrefix("https://"))
    }
}

internal class Api(val http: OkHttpClient, origin: String, account: Account) {
    val base = "$origin/api/v1/"
    private val auth = Credentials.basic(account.email, account.key, Charsets.UTF_8)

    suspend inline fun <reified T> get(path: String, params: Map<String, String> = emptyMap(), client: OkHttpClient = http): T {
        val url = requireNotNull((base + path).toHttpUrlOrNull()).newBuilder()
        params.forEach { (key, value) -> url.addQueryParameter(key, value) }
        return execute(Request.Builder().url(url.build()), client)
    }

    suspend fun post(path: String, params: Map<String, String>): JsonObject = form("POST", path, params)

    suspend inline fun <reified T> form(method: String, path: String, params: Map<String, String>): T {
        val form = FormBody.Builder()
        params.forEach { (key, value) -> form.add(key, value) }
        return execute(Request.Builder().url(base + path).method(method, OneShotForm(form.build())))
    }

    suspend inline fun <reified T> execute(builder: Request.Builder, client: OkHttpClient = http): T = withContext(Dispatchers.IO) {
        val request = builder.header("Authorization", auth).header("User-Agent", "Rill-Android/0.1").build()
        val text = client.newCall(request).awaitText()
        try {
            json.decodeFromString<T>(text)
        } catch (_: IllegalArgumentException) {
            throw ChatFailure(Problem.Server)
        }
    }
}

// Even with connection retries off, OkHttp can replay a 503 with Retry-After: 0.
internal class OneShotForm(private val form: FormBody) : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = form.contentType()
    override fun contentLength() = form.contentLength()
    override fun writeTo(sink: BufferedSink) = form.writeTo(sink)
}

internal suspend fun Call.awaitText(): String = suspendCancellableCoroutine { continuation ->
    continuation.invokeOnCancellation { cancel() }
    enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(ChatFailure(Problem.Network))
        override fun onResponse(call: Call, response: Response) {
            response.use {
                if (!it.isSuccessful) {
                    if (it.code == 400 && call.request().url.encodedPath == "/api/v1/events") {
                        val expired = runCatching {
                            json.parseToJsonElement(it.body.string()).jsonObject["code"]?.jsonPrimitive?.content == "BAD_EVENT_QUEUE_ID"
                        }.getOrDefault(false)
                        if (expired) {
                            continuation.resumeWithException(ExpiredQueue())
                            return
                        }
                    }
                    val problem = when (it.code) {
                        401 -> Problem.Credentials
                        403 -> Problem.Forbidden
                        429 -> Problem.RateLimit
                        else -> Problem.Server
                    }
                    continuation.resumeWithException(ChatFailure(problem))
                    return
                }
                try {
                    continuation.resume(it.body.string())
                } catch (e: IOException) {
                    onFailure(call, e)
                }
            }
        }
    })
}

private class ZulipClient(
    private val api: Api,
    override val me: Person,
    override val organization: String,
) : ChatClient, MessageClient by MessageApi(api), ComposerClient by ComposerApi(api), DownloadClient by DownloadApi(api),
    LibraryClient by LibraryApi(api, me), ScheduleClient by ScheduleApi(api, me), TopicClient by TopicApi(api),
    ChannelClient by ChannelApi(api, me), AvailabilityClient by AvailabilityApi(api), ProfileClient by ProfileApi(api),
    GroupClient by GroupApi(api), ViewClient by ViewApi(api), FolderClient by FolderApi(api) {
    override suspend fun people() = api.get<Members>("users").members.filter { it.active }.map(User::person)
    override suspend fun topics(channel: Channel) = api.get<Topics>("users/me/${channel.id}/topics",
        mapOf("allow_empty_topic_name" to "true")).topics.map { Topic(it.name, it.maxId) }

    override fun changes() = api.eventChanges(me)
    override suspend fun alertWords() = api.get<AlertList>("users/me/alert_words").words
    override suspend fun changeAlertWord(word: String, add: Boolean) = api.form<AlertList>(
        if (add) "POST" else "DELETE", "users/me/alert_words", mapOf("alert_words" to json.encodeToString(listOf(word))),
    ).words
    override suspend fun muteUser(id: Long, mute: Boolean) {
        api.form<JsonObject>(if (mute) "POST" else "DELETE", "users/me/muted_users/$id", emptyMap())
    }
    override suspend fun typing(target: TypingTarget, start: Boolean) = api.sendTyping(target, start)
    override suspend fun setPreference(key: Preference, value: Setting) = api.setPreference(key, value)
    override suspend fun setPrivacy(setting: Privacy, value: Boolean) {
        val result = api.form<JsonObject>("PATCH", "settings", mapOf(setting.property to value.toString()))
        if (!result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
    }

    override suspend fun messages(feed: Feed, position: Position, limit: Int): Page {
        val (anchor, before, after) = when (position) {
            Position.Latest -> Triple("newest", limit, 0)
            is Position.Before -> Triple(position.id.toString(), limit, 0)
            is Position.After -> Triple(position.id.toString(), 0, limit)
            is Position.Around -> Triple(position.id.toString(), limit / 2, limit / 2)
        }
        return api.get<Messages>("messages", mapOf(
            "anchor" to anchor, "num_before" to before.toString(), "num_after" to after.toString(),
            "include_anchor" to (position == Position.Latest || position is Position.Around).toString(),
            "allow_empty_topic_name" to "true", "apply_markdown" to "true", "narrow" to feed.narrow(me).toString(),
        )).page(me)
    }

    override suspend fun send(to: Conversation, text: String): Long =
        api.post("messages", to.destination() + ("content" to text)).getValue("id").jsonPrimitive.long

    override suspend fun markRead(ids: List<Long>) = api.flags(ids, "read", true)
    override suspend fun markRange(feed: Feed, read: Boolean, start: Long?) = api.markRange(feed, me, read, start)
}
