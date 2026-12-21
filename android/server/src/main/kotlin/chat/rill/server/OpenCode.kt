package chat.rill.server

import chat.rill.core.*
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/** OpenCode V2 has its own origin, credentials and HTTP client. Never follow pairing or API redirects. */
class OpenCode internal constructor(builder: OkHttpClient.Builder) : WritingService {
    constructor() : this(OkHttpClient.Builder())

    private val http by lazy {
        builder.followRedirects(false).retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }

    override suspend fun pair(link: String): WriterConnection {
        val url = link.toHttpUrl()
        require(url.isHttps && url.username.isEmpty() && url.password.isEmpty() && url.query == null && url.fragment == null)
        require(url.encodedPath.matches(Regex("/auth/connect/[A-Za-z0-9_-]+")))
        val token = exchange(url).string("token")
        require(!token.isNullOrBlank())
        return WriterConnection(url.newBuilder().encodedPath("/").build().toString().dropLast(1), token)
    }

    private suspend fun WriterConnection.api(path: String, body: JsonObject? = null, page: Boolean = false, cursor: String? = null): JsonObject {
        val url = "$origin/api/session$path".toHttpUrl().newBuilder().apply {
            if (cursor != null) addQueryParameter("cursor", cursor) else if (page) addQueryParameter("order", "asc")
        }.build()
        require(url.isHttps)
        return exchange(url, Credentials.basic("opencode", token), body)
    }

    override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
        val session = "ses_${request.id}"
        val prompt = "msg_${request.id}"
        val created = connection.api("", buildJsonObject {
            put("id", session)
            put("title", "Rill")
            putJsonArray("permissions") {
                addJsonObject { put("action", "*"); put("resource", "*"); put("effect", "deny") }
            }
        })
        check(created.getValue("data").jsonObject.string("id") == session)
        val queued = connection.api("/$session/prompt", buildJsonObject {
            put("id", prompt)
            put("text", "Write a Zulip message for me in the language of my instruction unless specified. " +
                "Return only the message body in Zulip Markdown. Do not use tools or send anything.\n\n${request.instruction}")
        }).getValue("data").jsonObject
        check(queued.string("sessionID") == session && queued.string("id") == prompt && queued.string("type") == "user")
    }

    override suspend fun answer(connection: WriterConnection, request: WritingRequest): String? {
        var cursor: String? = null
        var matched = false
        var reply: JsonObject? = null
        do {
            val page = connection.api("/ses_${request.id}/message", page = true, cursor = cursor)
            for (item in page.getValue("data").jsonArray) {
                val message = item.jsonObject
                when (message.string("type")) {
                    "user" -> {
                        if (message.string("id") != "msg_${request.id}" || matched) throw GenerationFailed()
                        matched = true
                    }
                    "assistant" -> if (matched) reply = message
                    "idle" -> if (matched) {
                        if (message.string("outcome") != "succeeded" || reply?.string("finish") != "stop" ||
                            reply.containsKey("error")) throw GenerationFailed()
                        return reply.getValue("content").jsonArray.mapNotNull {
                            it.jsonObject.takeIf { part -> part.string("type") == "text" }?.string("text")
                        }.joinToString("").takeIf { it.isNotBlank() } ?: throw GenerationFailed()
                    }
                }
            }
            cursor = page.getValue("cursor").jsonObject.string("next")
        } while (cursor != null)
        return null
    }

    private suspend fun exchange(url: HttpUrl, auth: String? = null, body: JsonObject? = null): JsonObject =
        suspendCancellableCoroutine { continuation ->
            val request = Request.Builder().url(url).header("Accept", "application/json").apply {
                if (auth != null) header("Authorization", auth)
                if (body != null) post(OneShotBody(body.toString().toRequestBody("application/json".toMediaType())))
            }.build()
            val call = http.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(IOException())
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            check(it.isSuccessful)
                            val source = it.body.source()
                            check(!source.request(2L * 1024 * 1024))
                            json.parseToJsonElement(source.readUtf8()).jsonObject
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
}

/** Local, deliberately fixed example. Demo instructions never leave the device. */
fun demoWriter(): WriterStorage {
    val service = object : WritingService {
        override suspend fun pair(link: String): WriterConnection = error("Demo is already connected")
        override suspend fun submit(connection: WriterConnection, request: WritingRequest) = Unit
        override suspend fun answer(connection: WriterConnection, request: WritingRequest): String {
            kotlinx.coroutines.delay(3000)
            return "Thanks for the update! I’ll review the changes this afternoon."
        }
    }
    return WriterStorage(service, WriterConnection("Demo", ""), demo = true) { _, _ -> }
}
