package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.TimeUnit

@Serializable private class FinishedUpload(val url: String, val filename: String)

/** A tus URL is temporary, account-specific and never itself a message attachment. */
internal class TusUpload private constructor(
    private val api: Api,
    private val file: Upload,
    private val chunkSize: Int,
    private val location: HttpUrl?,
    override val confirmed: Long = 0,
    private val attempted: Long = 0,
    private val fingerprint: ByteArray = byteArrayOf(),
) : UploadTransfer {
    constructor(api: Api, file: Upload, chunkSize: Int = 5 * 1024 * 1024) : this(api, file, chunkSize, null)

    private val size = requireNotNull(file.size)

    override suspend fun transfer(progress: suspend (UploadTransfer) -> Unit): Attachment {
        val caller = currentCoroutineContext().minusKey(Job)
        return withContext(Dispatchers.IO) {
            checkLimit()
            val client = api.http.newBuilder().callTimeout(5, TimeUnit.MINUTES)
                .writeTimeout(60, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
            val url = location ?: create(client)
            var offset = if (location == null) 0L else resume(client, url)
            suspend fun checkpoint(end: Long, hash: ByteArray) {
                withContext(caller) { progress(TusUpload(api, file, chunkSize, url, offset, end, hash)) }
            }
            if (location == null) checkpoint(0, fingerprint)
            val input = try { file.open() } catch (_: Exception) { throw ChatFailure(Problem.UploadAccess) }
            try {
                input.use {
                    val buffer = ByteArray(chunkSize)
                    val digest = MessageDigest.getInstance("SHA-256")
                    var hash = byteArrayOf()
                    var start = 0L
                    while (start < size) {
                        ensureActive()
                        val count = minOf(size - start, chunkSize.toLong()).toInt()
                        val end = start + count
                        input.readChunk(buffer, count, end == size)
                        // Android providers can return different bytes when reopened. Verify
                        // the whole prefix, including the last partially accepted chunk.
                        digest.update(hash)
                        digest.update(buffer, 0, count)
                        hash = digest.digest()
                        if (end == attempted && !hash.contentEquals(fingerprint)) throw ChatFailure(Problem.UploadAccess)
                        if (end > offset) {
                            checkpoint(end, hash)
                            checkLimit()
                            val skip = (offset - start).toInt()
                            val body = buffer.toRequestBody("application/offset+octet-stream".toMediaType(), skip, count - skip)
                            val response = request(client, Request.Builder().url(url).header("Upload-Offset", "$offset")
                                .patch(OneShotBody(body)))
                            if (response.headers["Upload-Offset"]?.toLongOrNull() != end) throw ChatFailure(Problem.Server)
                            if (end == size) return@withContext finish(response)
                            if (response.code != 204) throw ChatFailure(Problem.Server)
                            offset = end
                            checkpoint(end, hash)
                        }
                        start = end
                    }
                    throw ChatFailure(Problem.UploadLost)
                }
            } catch (_: IOException) { throw ChatFailure(Problem.UploadAccess) }
        }
    }

    private fun checkLimit() {
        if (api.featureLevel < 296) throw ChatFailure(Problem.Forbidden)
        if (api.uploadLimitMiB?.let { size > it * 1024L * 1024 } == true) throw ChatFailure(Problem.UploadSize)
    }

    private suspend fun request(client: OkHttpClient, builder: Request.Builder): ApiResponse {
        currentCoroutineContext().ensureActive()
        val reply = api.exchange(builder.header("Tus-Resumable", "1.0.0"), client)
        if (reply.headers["Tus-Resumable"] != "1.0.0") throw ChatFailure(Problem.Server)
        return reply
    }

    private suspend fun create(client: OkHttpClient): HttpUrl {
        fun encode(value: String) = Base64.getEncoder().encodeToString(value.toByteArray())
        val endpoint = (api.base + "tus/").toHttpUrl()
        val metadata = "filename ${encode(file.name)}" + (file.mime?.let { ",filetype ${encode(it)}" } ?: "")
        val response = request(client, Request.Builder().url(endpoint).header("Upload-Length", "$size")
            .header("Upload-Metadata", metadata).post(OneShotBody(byteArrayOf().toRequestBody())))
        val url = response.headers["Location"]?.let(endpoint::resolve) ?: throw ChatFailure(Problem.Server)
        if (response.code != 201 || url.scheme != endpoint.scheme || url.host != endpoint.host || url.port != endpoint.port ||
            url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null || url.query != null ||
            !url.encodedPath.startsWith(endpoint.encodedPath) || url.pathSegments.last().isBlank() ||
            url.pathSegments.any { '\\' in it || it.any(Char::isISOControl) || it.split('/').any { part -> part == ".." || part == "." } })
            throw ChatFailure(Problem.Server)
        return url
    }

    private suspend fun resume(client: OkHttpClient, url: HttpUrl): Long {
        val response = request(client, Request.Builder().url(url).head().header("Cache-Control", "no-cache"))
        val offset = response.headers["Upload-Offset"]?.toLongOrNull() ?: throw ChatFailure(Problem.Server)
        // A completed HEAD has no final JSON. Never guess its published URL or restart silently.
        if (response.headers["Upload-Length"]?.toLongOrNull() != size || offset !in confirmed..attempted || offset == size)
            throw ChatFailure(Problem.UploadLost)
        return offset
    }

    private fun finish(response: ApiResponse): Attachment {
        if (response.code != 200) throw ChatFailure(Problem.Server)
        val result = try { json.decodeFromString<FinishedUpload>(response.text) }
            catch (_: IllegalArgumentException) { throw ChatFailure(Problem.Server) }
        val link = uploadLink(result.url, "") ?: throw ChatFailure(Problem.Server)
        if (link.url != result.url || result.filename.isBlank()) throw ChatFailure(Problem.Server)
        return link.copy(name = result.filename)
    }
}

private suspend fun InputStream.readChunk(buffer: ByteArray, count: Int, last: Boolean) {
    try {
        var read = 0
        while (read < count) {
            currentCoroutineContext().ensureActive()
            val n = read(buffer, read, count - read)
            if (n <= 0) throw IOException()
            read += n
        }
        if (last && read() != -1) throw IOException()
    } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        throw ChatFailure(Problem.UploadAccess)
    }
}
