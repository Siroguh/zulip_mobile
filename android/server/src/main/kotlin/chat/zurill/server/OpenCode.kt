package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException
import kotlin.io.encoding.Base64

internal class OpenCodeHttpError(val code: Int) : IllegalStateException()

/** OpenCode V2 has its own origin, credentials and HTTP client. Never follow pairing or API redirects. */
class OpenCode internal constructor(builder: OkHttpClient.Builder) : WritingService {
    constructor() : this(OkHttpClient.Builder())

    private val http by lazy {
        builder.followRedirects(false).retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()
    }

    companion object {
        private const val JSON_LIMIT = 2L * 1024 * 1024
        // The inbox acknowledgement can echo all inputs. One history page can hold both directions.
        private const val ENCODED_LIMIT = (WRITING_BYTE_LIMIT / 3L + WRITING_FILE_LIMIT) * 4

        // V2 checks internal edits relative to the location and external edits by canonical
        // absolute path. A parent traversal can still be inside a larger project worktree.
        // Shell, browser and external tools require a server-side filesystem sandbox.
        private fun WriterWorkspace.writingPermissions() = buildJsonArray {
            fun rule(action: String, resource: String, effect: String) = addJsonObject {
                put("action", action); put("resource", resource); put("effect", effect)
            }
            rule("*", "*", "allow")
            rule("edit", "/*", "deny")
            rule("edit", "$directory/*", "allow")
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

    override suspend fun pair(link: String, workspace: WriterWorkspace): WriterConnection {
        val url = requireNotNull(pairingUrl(link))
        val token = exchange(url) { jsonBody() }.string("token")
        require(!token.isNullOrBlank())
        return WriterConnection(url.origin(), token, workspace)
    }

    private fun WriterConnection.requireWorkspace() = workspace ?: throw WritingSessionFailure()

    override suspend fun version(connection: WriterConnection): String {
        connection.requireWorkspace()
        val version = connection.api("info").string("version")
        return requireNotNull(version?.takeIf { it.matches(Regex("[A-Za-z0-9.+_-]{1,80}")) })
    }

    private suspend fun WriterConnection.api(path: String, body: JsonObject? = null, limit: Long = JSON_LIMIT,
                                             mediaRefs: Boolean = false,
                                             query: HttpUrl.Builder.() -> Unit = {}): JsonObject {
        val url = "$origin/api/$path".toHttpUrl().newBuilder().apply(query).build()
        return exchange(url, Credentials.basic("opencode", token), body, mediaRefs = mediaRefs) { jsonBody(limit) }
    }

    private fun WriterWorkspace.verifySession(response: JsonObject, session: String) {
        val data = response["data"] as? JsonObject ?: throw WritingSessionFailure()
        if (data.string("id") != session || data["location"] != buildJsonObject { put("directory", directory) } ||
            data["permissions"] != writingPermissions()) throw WritingSessionFailure()
    }

    override suspend fun submit(connection: WriterConnection, request: WritingRequest) {
        val workspace = connection.requireWorkspace()
        val session = "ses_${request.id}"
        val prompt = "msg_${request.id}"
        // Session creation can echo a nonexistent directory, or return an existing session
        // unchanged on retry. Resolve the location and verify the actual session every time.
        try {
            val location = connection.api("location") {
                addQueryParameter("location[directory]", workspace.directory)
            }
            if (location.string("directory") != workspace.directory) throw WritingSessionFailure()
            val created = connection.api("session", buildJsonObject {
                put("id", session)
                put("title", "Zurill")
                putJsonObject("location") { put("directory", workspace.directory) }
                put("permissions", workspace.writingPermissions())
            })
            workspace.verifySession(created, session)
        } catch (e: CancellationException) {
            throw e
        } catch (_: IllegalStateException) {
            throw WritingSessionFailure()
        } catch (_: IllegalArgumentException) {
            throw WritingSessionFailure()
        }
        withContext(Dispatchers.Default) {
            val queued = connection.api("session/$session/prompt", buildJsonObject {
                put("id", prompt)
                put("text", "Write a Zulip message for me in the language of my instruction unless specified.\n\n${request.instruction}")
                if (request.inputs.isNotEmpty()) putJsonArray("files") {
                    for (file in request.inputs) addJsonObject {
                        put("uri", "data:${file.mime};base64,${Base64.encode(file.bytes())}")
                        put("name", file.name)
                        putJsonObject("source") { put("type", "inline") }
                    }
                }
            }, limit = JSON_LIMIT + if (request.inputs.isEmpty()) 0L else ENCODED_LIMIT).getValue("data").jsonObject
            check(queued.string("sessionID") == session && queued.string("id") == prompt && queued.string("type") == "user")
        }
    }

    override suspend fun answer(connection: WriterConnection, request: WritingRequest): String? =
        answerWithFiles(connection, request)?.text

    override suspend fun answerWithFiles(connection: WriterConnection, request: WritingRequest): WritingAnswer? =
        withContext(Dispatchers.Default) { connection.completedTurn(request) }

    private suspend fun WriterConnection.completedTurn(request: WritingRequest): WritingAnswer? {
        val workspace = requireWorkspace()
        val session = "ses_${request.id}"
        // An accepted request can predate the local workspace binding or have moved on the server.
        workspace.verifySession(api("session/$session"), session)
        val files = OpenCodeFiles(session, request.inputs, workspace)
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        var matched = false
        var reply: String? = null
        do {
            val page = api("session/$session/message", limit = JSON_LIMIT + 2 * ENCODED_LIMIT, mediaRefs = true) {
                if (cursor == null) addQueryParameter("order", "asc") else addQueryParameter("cursor", cursor)
            }
            for (item in page.getValue("data").jsonArray) {
                val message = item.jsonObject
                if ("sessionID" in message && message.string("sessionID") != session) throw GenerationFailed()
                when (message.string("type")) {
                    "location-switched" -> files.locationChanged()
                    "user" -> {
                        if (message.string("id") != "msg_${request.id}" || matched) throw GenerationFailed()
                        matched = true
                    }
                    "synthetic" -> if (matched) files.generated(message)
                    "assistant" -> if (matched) {
                        reply = null
                        if ("error" in message) continue
                        val content = message.getValue("content").jsonArray
                        files.collect(content)
                        if (message.string("finish") == "stop") reply = content.mapNotNull {
                            it.jsonObject.takeIf { part -> part.string("type") == "text" }?.string("text")
                        }.joinToString("")
                    }
                    "idle" -> if (matched) {
                        if (message.string("outcome") != "succeeded" || "error" in message || reply == null)
                            throw GenerationFailed()
                        return files.answer(reply, metadata = { path -> api("experimental/$path") },
                            download = { path, limit -> download("$origin/api/experimental/$path".toHttpUrl(), limit) },
                            readFile = { relative, limit ->
                                val url = "$origin/api/fs/read".toHttpUrl().newBuilder()
                                for (segment in relative.split('/')) url.addPathSegment(segment)
                                url.addQueryParameter("location[directory]", workspace.directory)
                                download(url.build(), limit)
                            })
                    }
                }
            }
            cursor = page.getValue("cursor").jsonObject.string("next")
            if (cursor != null) check(cursor.length <= 8192 && seen.add(cursor) && seen.size <= 32)
        } while (cursor != null)
        return null
    }

    private suspend fun WriterConnection.download(url: HttpUrl, limit: Int) =
        exchange(url, Credentials.basic("opencode", token), binary = true) {
            check(code == 200)
            bounded(limit.toLong()).readByteArray()
        }

    private fun Response.bounded(limit: Long) = body.source().also {
        check(body.contentLength() <= limit && !it.request(limit + 1))
    }

    // Avoid a second full JSON string alongside large base64 fields on Android.
    @OptIn(ExperimentalSerializationApi::class)
    private fun Response.jsonBody(limit: Long = JSON_LIMIT) =
        json.decodeFromStream<JsonObject>(bounded(limit).inputStream())

    @OptIn(ExperimentalSerializationApi::class)
    private fun JsonObject.requestBody(): RequestBody {
        val buffer = Buffer()
        json.encodeToStream(this, buffer.outputStream())
        return OneShotBody(buffer.readByteString().toRequestBody("application/json".toMediaType()))
    }

    private suspend fun <T> exchange(url: HttpUrl, auth: String? = null, body: JsonObject? = null,
                                     binary: Boolean = false, mediaRefs: Boolean = false, read: Response.() -> T): T =
        suspendCancellableCoroutine { continuation ->
            require(url.isHttps)
            val request = Request.Builder().url(url).apply {
                header("Accept", if (binary) "*/*" else "application/json")
                if (mediaRefs) header("X-OpenCode-Capabilities", "experimental-media-uri")
                if (auth != null) header("Authorization", auth)
                if (body != null) post(body.requestBody())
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
                            if (!it.isSuccessful) throw OpenCodeHttpError(it.code)
                            it.read()
                        }
                    }
                    continuation.resumeWith(result)
                }
            })
        }
}
