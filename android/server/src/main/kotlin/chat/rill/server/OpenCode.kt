package chat.rill.server

import chat.rill.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException

/** OpenCode V2 has its own origin, credentials and HTTP client. Never follow pairing or API redirects. */
class OpenCode internal constructor(builder: OkHttpClient.Builder) : WritingService {
    constructor() : this(OkHttpClient.Builder())

    private val http by lazy {
        builder.followRedirects(false).retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }

    companion object {
        const val WRITING_DIRECTORY = "/home/writer/zulip-opencode"

        // V2 checks internal edits relative to the location and external edits by canonical
        // absolute path. A parent traversal can still be inside a larger project worktree.
        // Shell, browser and external tools require a server-side filesystem sandbox.
        private val writingPermissions = buildJsonArray {
            fun rule(action: String, resource: String, effect: String) = addJsonObject {
                put("action", action); put("resource", resource); put("effect", effect)
            }
            rule("*", "*", "allow")
            rule("edit", "/*", "deny")
            rule("edit", "$WRITING_DIRECTORY/*", "allow")
            for (path in listOf("..", "../*", "*/..", "*/../*")) rule("edit", path, "deny")
        }

        private val codePattern = Regex("[A-Za-z0-9_-]+")

        private fun HttpUrl.trustedFormat() = isHttps && username.isEmpty() && password.isEmpty() &&
            query == null && fragment == null

        // The CLI prints a URL but its QR contains a code and a list of candidate servers.
        // Never try several hosts with the same credential. Preview and redeem the same URL.
        private fun pairingUrl(input: String): HttpUrl? {
            val text = input.trim()
            if (text.length !in 1..8192) return null
            if (!text.startsWith('{')) {
                val url = text.toHttpUrlOrNull() ?: return null
                return url.takeIf { it.trustedFormat() && it.encodedPathSegments.size == 3 &&
                    it.encodedPath.startsWith("/auth/connect/") && codePattern.matches(it.encodedPathSegments.last()) }
            }
            val qr = try { json.parseToJsonElement(text) as? JsonObject } catch (_: IllegalArgumentException) { null }
                ?: return null
            val code = (qr["code"] as? JsonPrimitive)?.takeIf { it.isString && codePattern.matches(it.content) }
                ?.content ?: return null
            val urls = qr["urls"] as? JsonArray ?: return null
            val server = urls.mapNotNull { item ->
                (item as? JsonPrimitive)?.content?.toHttpUrlOrNull()?.takeIf { it.trustedFormat() && it.encodedPath == "/" }
            }.distinct().singleOrNull() ?: return null
            return server.newBuilder().addPathSegments("auth/connect").addPathSegment(code).build()
        }

        /** Preview the exact origin before either a QR scan or a paste can cause network traffic. */
        fun pairingOrigin(link: String): String? = pairingUrl(link)?.origin()

        private fun HttpUrl.origin() = newBuilder().encodedPath("/").build().toString().dropLast(1)
    }

    override suspend fun pair(link: String): WriterConnection {
        val url = requireNotNull(pairingUrl(link))
        val token = exchange(url).string("token")
        require(!token.isNullOrBlank())
        return WriterConnection(url.origin(), token)
    }

    override suspend fun version(connection: WriterConnection): String {
        val version = connection.api("info").string("version")
        return requireNotNull(version?.takeIf { it.matches(Regex("[A-Za-z0-9.+_-]{1,80}")) })
    }

    private suspend fun WriterConnection.api(path: String, body: JsonObject? = null,
                                             query: HttpUrl.Builder.() -> Unit = {}): JsonObject {
        val url = "$origin/api/$path".toHttpUrl().newBuilder().apply(query).build()
        require(url.isHttps)
        return exchange(url, Credentials.basic("opencode", token), body)
    }

    override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
        val session = "ses_${request.id}"
        val prompt = "msg_${request.id}"
        // Session creation can echo a nonexistent directory, or return an existing session
        // unchanged on retry. Resolve the location and verify the actual session every time.
        try {
            val location = connection.api("location") {
                addQueryParameter("location[directory]", WRITING_DIRECTORY)
            }
            if (location.string("directory") != WRITING_DIRECTORY) throw WritingSessionFailure()
            val created = connection.api("session", buildJsonObject {
                put("id", session)
                put("title", "Rill")
                putJsonObject("location") { put("directory", WRITING_DIRECTORY) }
                put("permissions", writingPermissions)
            })["data"] as? JsonObject
            if (created?.string("id") != session ||
                (created["location"] as? JsonObject)?.string("directory") != WRITING_DIRECTORY ||
                created["permissions"] != writingPermissions) throw WritingSessionFailure()
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            throw WritingSessionFailure()
        } catch (_: IllegalArgumentException) {
            throw WritingSessionFailure()
        }
        val queued = connection.api("session/$session/prompt", buildJsonObject {
            put("id", prompt)
            put("text", "Write a Zulip message for me in the language of my instruction unless specified.\n\n${request.instruction}")
        }).getValue("data").jsonObject
        check(queued.string("sessionID") == session && queued.string("id") == prompt && queued.string("type") == "user")
    }

    override suspend fun answer(connection: WriterConnection, request: WritingRequest): String? {
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        var matched = false
        var reply: JsonObject? = null
        do {
            val page = connection.api("session/ses_${request.id}/message") {
                if (cursor == null) addQueryParameter("order", "asc") else addQueryParameter("cursor", cursor)
            }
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
            if (cursor != null) check(seen.add(cursor) && seen.size <= 32)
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
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(when {
                    auth != null -> IOException()
                    e is SSLException -> PairingFailure(WritingIssue.PairTls)
                    else -> PairingFailure(WritingIssue.PairNetwork)
                })
                override fun onResponse(call: Call, response: Response) {
                    val result = runCatching {
                        response.use {
                            if (auth == null && it.code == 401) throw PairingFailure(WritingIssue.PairRejected)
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
        override suspend fun version(connection: WriterConnection): String = error("No demo server")
        override suspend fun submit(connection: WriterConnection, request: WritingRequest) = Unit
        override suspend fun answer(connection: WriterConnection, request: WritingRequest): String {
            kotlinx.coroutines.delay(3000)
            return "Thanks for the update! I’ll review the changes this afternoon."
        }
    }
    return WriterStorage(service, WriterConnection("Demo", ""), demo = true) { _, _ -> }
}
