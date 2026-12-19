package chat.rill.server

import chat.rill.core.*
import kotlinx.coroutines.*
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl
import okhttp3.Request
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable private data class FileAccess(val url: String)

internal class DownloadApi(private val api: Api) : DownloadClient {
    // Signed links are single-purpose. Never add the API Authorization header or cache the response.
    private val files = api.http.newBuilder().cache(null).followRedirects(true).followSslRedirects(false)
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()

    override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) {
        if (!path.startsWith("/user_uploads/") || uploadLink(path, "")?.url != path) throw ChatFailure(Problem.Server)
        val access = api.get<FileAccess>(path.drop(1))
        val base = api.base.toHttpUrl()
        val url = base.resolve(access.url) ?: throw ChatFailure(Problem.Server)
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.scheme != base.scheme) throw ChatFailure(Problem.Server)
        transfer(url, output, progress)
    }

    override suspend fun downloadAvatar(url: String, output: OutputStream) {
        val base = api.base.toHttpUrl()
        val picture = base.resolve(url) ?: throw ChatFailure(Problem.Server)
        if (picture.scheme != base.scheme || picture.username.isNotEmpty() || picture.password.isNotEmpty()) {
            throw ChatFailure(Problem.Server)
        }
        transfer(picture, output) { _, _ -> }
    }

    private suspend fun transfer(url: HttpUrl, output: OutputStream, progress: (Long, Long?) -> Unit) {
        val call = files.newCall(Request.Builder().url(url).build())
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine<Unit> { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    call.execute().use { response ->
                        if (!response.isSuccessful) throw ChatFailure(if (response.code == 403) Problem.Forbidden else Problem.Server)
                        val input = response.body.byteStream()
                        val total = response.body.contentLength().takeIf { it >= 0 }
                        val buffer = ByteArray(64 * 1024)
                        var bytes = 0L
                        while (continuation.isActive) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            try { output.write(buffer, 0, count) } catch (_: IOException) { throw ChatFailure(Problem.Storage) }
                            bytes += count
                            progress(bytes, total)
                        }
                    }
                    continuation.resume(Unit)
                } catch (_: IOException) {
                    continuation.resumeWithException(ChatFailure(Problem.Network))
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
    }
}
