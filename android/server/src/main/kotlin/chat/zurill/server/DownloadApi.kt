package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@Serializable private data class FileAccess(val url: String)
@Serializable private data class ThumbnailStatus(@SerialName("has_thumbnail") val ready: Boolean)

@Serializable internal class ThumbnailFormat(
    val name: String = "", val format: String = "", val animated: Boolean? = null,
    @SerialName("max_width") val width: Int = 0, @SerialName("max_height") val height: Int = 0,
)

// Every uploaded image has a still, even if the original is animated. Do not select a
// high-resolution transcode or interpolate an arbitrary server-provided path component.
internal fun List<ThumbnailFormat>.preferredStill() = asSequence().filter {
    it.animated == false && it.width in 1..1600 && it.height in 1..1600 && it.format in setOf("webp", "jpg", "png", "gif") &&
        it.name == "${it.width}x${it.height}.${it.format}"
}.minByOrNull { kotlin.math.abs(it.width - 840) }?.name

internal fun List<ThumbnailFormat>.preferredAnimation() = asSequence().filter {
    it.animated == true && it.width in 1..1600 && it.height in 1..1600 && it.format in setOf("webp", "gif") &&
        it.name == "${it.width}x${it.height}-anim.${it.format}"
}.minByOrNull { kotlin.math.abs(it.width - 840) }?.name

/** Use the anonymous, redirect-free client for proxy previews and GIF requests. Bound
 * streaming bodies even when Content-Length is absent. */
internal suspend fun OkHttpClient.publicBytes(request: Request, limit: Int,
                                              accepts: (Response) -> Boolean = { true }): ByteArray = suspendCancellableCoroutine { result ->
    val call = newCall(request)
    result.invokeOnCancellation { call.cancel() }
    call.enqueue(object : Callback {
        override fun onFailure(call: Call, e: IOException) = result.resumeWithException(ChatFailure(Problem.Network))
        override fun onResponse(call: Call, response: Response) {
            response.use {
                try {
                    if (!it.isSuccessful) throw ChatFailure(if (it.code == 429) Problem.RateLimit else Problem.Server)
                    if (!accepts(it)) throw ChatFailure(Problem.Server)
                    val source = it.body.source()
                    if (it.body.contentLength() > limit || source.request(limit + 1L)) throw ChatFailure(Problem.Server)
                    result.resume(source.readByteArray())
                } catch (e: ChatFailure) { result.resumeWithException(e) }
                catch (e: IOException) { onFailure(call, e) }
            }
        }
    })
}

internal class DownloadApi(private val api: Api) : DownloadClient {
    // Both authenticated lookups and anonymous previews may use the full budget.
    // Downloads also bounds the whole operation, including redirects and fallback.
    private val previews = api.publicHttp.newBuilder().callTimeout(PREVIEW_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .connectTimeout(PREVIEW_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(PREVIEW_TIMEOUT_MS, TimeUnit.MILLISECONDS).build()

    override suspend fun linkedMedia(media: LinkedMedia): ByteArray {
        if (api.origin != "https://${media.organization}") throw ChatFailure(Problem.Forbidden)
        val video = media.kind == LinkedMedia.Kind.VideoFrame
        val request = Request.Builder().url(api.origin + media.path).header("Accept-Encoding", "identity")
        // A fast-start video may have a decodable frame near the beginning. Never fetch the rest.
        if (video) request.header("Range", "bytes=0-${LinkedMedia.BYTE_LIMIT - 1}")
        return previews.publicBytes(request.build(), LinkedMedia.BYTE_LIMIT) { response ->
            val type = response.body.contentType() ?: return@publicBytes false
            if (video) response.code in setOf(200, 206) && type.type == "video" &&
                type.subtype in setOf("mp4", "webm", "quicktime", "3gpp", "x-matroska")
            else response.code == 200 && type.type == "image" &&
                type.subtype in setOf("jpeg", "png", "gif", "webp", "avif", "heic", "heif", "bmp")
        }
    }

    override suspend fun linkedGif(image: LinkedGif): ByteArray {
        val url = if (image.proxied) api.origin + image.path else image.original
        return previews.publicBytes(Request.Builder().url(url).build(), LinkedMedia.BYTE_LIMIT)
    }

    // Signed links are single-purpose. Never add the API Authorization header or cache the response.
    private val files = api.publicHttp.newBuilder().followRedirects(true).followSslRedirects(false)
        .callTimeout(0, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build()
    private val previewFiles = previews.newBuilder().followRedirects(true).followSslRedirects(false).build()

    override val pendingThumbnailFormat = api.pendingThumbnailFormat.asStateFlow()
    override val animatedThumbnailFormat = api.animatedThumbnailFormat.asStateFlow()

    override suspend fun thumbnailReady(thumbnail: Thumbnail): Boolean {
        if (!thumbnail.pending || api.featureLevel < 479 || thumbnail.path.substringAfterLast('/') != pendingThumbnailFormat.value)
            throw ChatFailure(Problem.Forbidden)
        val path = thumbnail.file.url.removePrefix("/user_uploads/")
        return api.get<ThumbnailStatus>("thumbnail/status/$path", client = previews).ready
    }

    override suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream) {
        // Zulip serves thumbnails directly or redirects to signed storage. Drop credentials even
        // for same-origin redirects. The caller decides whether to try the original separately.
        val call = api.thumbnailCall(thumbnail, previews)
        val redirect = transfer(call, output) { _, _ -> } ?: return
        val origin = call.request().url
        val url = origin.resolve(redirect) ?: throw ChatFailure(Problem.Server)
        if (url.scheme != origin.scheme || url.username.isNotEmpty() || url.password.isNotEmpty()) throw ChatFailure(Problem.Server)
        transfer(url, output, { _, _ -> }, preview = true)
    }

    override suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) =
        download(path, output, progress, preview = false)

    override suspend fun downloadPreview(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) =
        download(path, output, progress, preview = true)

    private suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit, preview: Boolean) {
        val file = uploadPath(path) ?: throw ChatFailure(Problem.Server)
        val access = api.get<FileAccess>(file.url.drop(1), client = if (preview) previews else api.http)
        val base = api.base.toHttpUrl()
        val url = base.resolve(access.url) ?: throw ChatFailure(Problem.Server)
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.scheme != base.scheme) throw ChatFailure(Problem.Server)
        transfer(url, output, progress, preview)
    }

    override suspend fun downloadSenderAvatar(path: String, output: OutputStream) {
        if (!isSenderAvatarPath(path)) throw ChatFailure(Problem.Forbidden)
        // A message must never trigger a request to an external avatar service, even via redirect.
        val call = api.publicHttp.newCall(Request.Builder().url(api.origin + path).build())
        if (transfer(call, output) { _, _ -> } != null) throw ChatFailure(Problem.Forbidden)
    }

    override suspend fun downloadAvatar(url: String, output: OutputStream) {
        val base = api.base.toHttpUrl()
        val picture = base.resolve(url) ?: throw ChatFailure(Problem.Server)
        if (picture.scheme != base.scheme || picture.username.isNotEmpty() || picture.password.isNotEmpty()) {
            throw ChatFailure(Problem.Server)
        }
        transfer(picture, output, { _, _ -> })
    }

    internal suspend fun transfer(url: HttpUrl, output: OutputStream, progress: (Long, Long?) -> Unit, preview: Boolean = false) {
        val client = if (preview) previewFiles else files
        val call = client.newCall(Request.Builder().url(url).build())
        if (transfer(call, output, preview, progress) != null) throw ChatFailure(Problem.Server)
    }

    private suspend fun transfer(call: Call, output: OutputStream, reportSize: Boolean = false,
                                 progress: (Long, Long?) -> Unit): String? =
        withContext(Dispatchers.IO) {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { call.cancel() }
                try {
                    call.execute().use { response ->
                        if (response.isRedirect) {
                            continuation.resume(response.header("Location") ?: throw ChatFailure(Problem.Server))
                            return@suspendCancellableCoroutine
                        }
                        if (!response.isSuccessful) throw ChatFailure(if (response.code == 403) Problem.Forbidden else Problem.Server)
                        val input = response.body.byteStream()
                        val total = response.body.contentLength().takeIf { it >= 0 }
                        if (reportSize && total != null) progress(0L, total)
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
                    continuation.resume(null)
                } catch (_: IOException) {
                    continuation.resumeWithException(ChatFailure(Problem.Network))
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
}
