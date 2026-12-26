package chat.zurill.core

import java.io.ByteArrayOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

private const val VIDEO_PREVIEW_BYTES = 2 * 1024 * 1024
private class PrefixComplete : Exception()

/** Stop the scoped transfer as soon as the prefix is full, even with no progress
 * reports or a chunk straddling the cutoff. The rest is only for explicit playback. */
private class VideoPrefix : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (count < VIDEO_PREVIEW_BYTES) super.write(b)
        if (count == VIDEO_PREVIEW_BYTES) throw PrefixComplete()
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        super.write(bytes, offset, minOf(length, VIDEO_PREVIEW_BYTES - count))
        if (count == VIDEO_PREVIEW_BYTES) throw PrefixComplete()
    }
}

/** Share only within a workspace. Cache decoded stills, never the video bytes. */
class VideoPreviews<T : Any> internal constructor(scope: CoroutineScope, private val client: DownloadClient,
        private val permits: Semaphore, private val cached: (String) -> T?, private val store: (String, T) -> Unit,
        private val decode: suspend (bytes: ByteArray, thumbnail: Boolean) -> T) {
    private val requests = ImageRequests<T>(scope)

    suspend fun frame(file: Attachment, thumbnail: Thumbnail?): T = previewTimeout {
        require(file.isVideo && previewUpload(file.url, "") == file && (thumbnail == null || thumbnail.file == file))
        if (thumbnail != null) {
            try {
                return@previewTimeout load(thumbnail.path, thumbnail)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
        load(file.url, null)
    }

    private suspend fun load(path: String, thumbnail: Thumbnail?): T = cached(path) ?: requests.load(path) {
        permits.withPermit {
            val context = currentCoroutineContext()
            val output = if (thumbnail != null) {
                PreviewBuffer(VIDEO_PREVIEW_BYTES).also { client.thumbnail(thumbnail, it) }
            } else {
                val prefix = VideoPrefix()
                try {
                    client.downloadPreview(path, prefix) { _, _ -> context.ensureActive() }
                } catch (_: PrefixComplete) {
                    // This is a usable partial video, unlike a truncated image thumbnail.
                }
                prefix
            }
            context.ensureActive()
            val frame = decode(output.toByteArray(), thumbnail != null)
            context.ensureActive()
            store(path, frame)
            frame
        }
    }
}
