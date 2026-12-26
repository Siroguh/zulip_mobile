package chat.zurill.core

import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

// Cheap HTML prefilter only. Always validate the actual target with uploadLink.
fun String.mayContainUpload() = "user_uploads/" in this

// Zulip can omit the initial slash in rendered links. Never resolve arbitrary relative paths.
internal fun String.rootedUploadPath() = if (startsWith("user_uploads/")) "/$this" else this

private val nestedEscape = Regex("%[0-9a-fA-F]{2}")

/** A canonical upload path can be exchanged for short-lived access on this account only. */
fun uploadLink(href: String, organization: String): Attachment? {
    if (!href.mayContainUpload() || href.startsWith("//")) return null
    val link = runCatching { URI(href.rootedUploadPath().replace(" ", "%20")) }.getOrNull() ?: return null
    if (link.isOpaque || link.userInfo != null) return null
    if (link.isAbsolute || link.rawAuthority != null) {
        if (!link.scheme.equals("https", true) || link.host == null ||
            !link.rawAuthority.removeSuffix(":443").equals(organization.removeSuffix(":443"), true)) return null
    }
    val path = link.rawPath ?: return null
    if (!path.startsWith("/user_uploads/") || path.contains("%2f", true)) return null
    val realm = path.removePrefix("/user_uploads/").substringBefore('/')
    if (realm.toLongOrNull() == null || !realm.all { it in '0'..'9' }) return null
    val parts = link.path.removePrefix("/user_uploads/").split('/')
    if (parts.size < 2 || parts.any { part ->
            part.isBlank() || part == "." || part == ".." || nestedEscape.containsMatchIn(part) ||
                part.any { it.isISOControl() || it == '\\' }
        }) return null
    return Attachment(parts.last(), path)
}

/** Transfer inputs must be exact encoded paths, without an origin, query or fragment. */
fun uploadPath(path: String) = uploadLink(path, "")?.takeIf { it.url == path.rootedUploadPath() }

private val noThumbnailFormat = MutableStateFlow<String?>(null).asStateFlow()

interface DownloadClient {
    suspend fun linkedMedia(media: LinkedMedia): ByteArray = throw ChatFailure(Problem.Forbidden)
    suspend fun linkedGif(image: LinkedGif): ByteArray = throw ChatFailure(Problem.Forbidden)
    val pendingThumbnailFormat: StateFlow<String?> get() = noThumbnailFormat
    val animatedThumbnailFormat: StateFlow<String?> get() = noThumbnailFormat
    suspend fun thumbnailReady(thumbnail: Thumbnail): Boolean = false
    suspend fun thumbnail(thumbnail: Thumbnail, output: OutputStream)
    suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit)
    suspend fun downloadPreview(path: String, output: OutputStream, progress: (Long, Long?) -> Unit) =
        download(path, output, progress)
    suspend fun downloadAvatar(url: String, output: OutputStream)
    suspend fun downloadSenderAvatar(path: String, output: OutputStream) = downloadAvatar(path, output)
}

// Message avatars may also point to external services. Never use those for
// automatic inline pictures, nor compute an address from a user's email.
private val avatarPath = Regex("""/user_avatars/(?:[0-9]+/)?[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9]+)?(?:\?v=[0-9]+)?""")
fun isSenderAvatarPath(path: String) = path.length <= 512 && avatarPath.matches(path)

fun Message.senderAvatar(organization: String): String? {
    if (collapsed || action && widget != null) return null
    val path = avatar?.removePrefix("https://$organization") ?: return null
    return path.takeIf(::isSenderAvatarPath)
}

data class SenderDetails(val avatar: String? = null, val emoji: Emoji? = null)

fun Workspace.senderDetails(message: Message, organization: String, statuses: Map<Long, UserStatus>): SenderDetails {
    if (!mutesLoaded || message.collapsed || message.sender.id in mutedUsers || message.conversation.mutedDirect(mutedUsers))
        return SenderDetails()
    return SenderDetails(message.senderAvatar(organization), statuses[message.sender.id]?.emoji)
}

private val imageTypes = setOf("png", "jpg", "jpeg", "gif", "webp", "avif", "heic", "heif", "bmp")
val Attachment.isImage get() = name.substringAfterLast('.', "").lowercase() in imageTypes
private val videos = setOf("mp4", "m4v", "webm", "mov", "mkv", "3gp")
private val audio = setOf("mp3", "m4a", "aac", "ogg", "opus", "wav", "flac")
val Attachment.isVideo get() = name.substringAfterLast('.', "").lowercase() in videos
val Attachment.isAudio get() = name.substringAfterLast('.', "").lowercase() in audio
const val playbackLimitMiB = 1024

/** A thumbnail must belong to this exact upload. */
class Thumbnail private constructor(val file: Attachment, val path: String, val pending: Boolean) {
    /** The server may omit data-animated on older WebP uploads. The thumbnail's
     * own extension says nothing about the format of the original. */
    fun webPOnDemand(image: InlineImage) = !image.animated && !image.knownStill && file.name.endsWith(".webp", true)

    companion object {
        private val format = Regex("[a-zA-Z0-9_-]+\\.[a-zA-Z0-9]+")

        fun animation(image: InlineImage, organization: String, variant: String?): Thumbnail? {
            if (!image.animated || image.pending || variant == null || !format.matches(variant)) return null
            val still = from(image, organization) ?: return null
            val path = still.path.substringBeforeLast('/') + "/" + variant
            return if (path == still.path) null else Thumbnail(still.file, path, false)
        }

        fun from(image: InlineImage, organization: String, pendingFormat: String? = null): Thumbnail? {
            val file = previewUpload(image.original, organization)?.takeIf { it.isImage } ?: return null
            return matching(file, image, organization, pendingFormat)
        }

        // Only use a supplied still. Never synthesize a video thumbnail or include one in print.
        fun video(image: InlineImage, organization: String): Thumbnail? {
            val file = previewUpload(image.original, organization)?.takeIf { it.isVideo } ?: return null
            if (image.src.length !in 1..4608 || image.src.substringAfterLast('.', "").lowercase() !in imageTypes) return null
            return matching(file, image, organization, null)
        }

        private fun matching(file: Attachment, image: InlineImage, organization: String, pendingFormat: String?): Thumbnail? {
            // MessageBody removes src beyond the per-message preview budget, including spinners.
            if (image.src.isBlank()) return null
            val name = if (image.pending) pendingFormat ?: return null else image.src.substringAfterLast('/')
            if (!format.matches(name)) return null
            val path = "/user_uploads/thumbnail/${file.url.removePrefix("/user_uploads/")}/$name"
            if (!image.pending && image.src.rootedUploadPath() != path &&
                (organization.isBlank() || image.src != "https://$organization$path")) return null
            return Thumbnail(file, path, image.pending)
        }
    }
}

/** The upload path identifies the selection even when the message order changes. */
data class GalleryItem(val file: Attachment, val sender: Person, val timestamp: Long, val image: InlineImage?)

internal fun Message.galleryFiles(organization: String): List<GalleryItem> {
    if (collapsed || widget != null || !html.mayContainUpload()) return emptyList()
    val images = mutableMapOf<String, InlineImage>()
    val files = body.media(organization) { image ->
        if (image.src.isNotBlank()) uploadLink(image.original, organization)?.let { images[it.url] = image }
    }
    return files.map { GalleryItem(it, sender, timestamp, images[it.url].takeUnless { previewsHidden }) }
}

/** Do not include an unrevealed spoiler, collapsed message or muted sender in gallery navigation. */
fun Workspace.gallery(organization: String, lookup: LookupPage? = null): List<Attachment> =
    (lookup?.visible(this) ?: transcriptMessages()).asSequence()
        .filter { !it.collapsed && it.widget == null && it.sender.id !in mutedUsers && it.html.mayContainUpload() }
        .flatMap { it.body.media(organization) }.distinctBy { it.url }.toList()

fun MessageBody.images(organization: String) = media(organization).filter(Attachment::isImage)

fun MessageBody.uploads(organization: String, image: (InlineImage) -> Unit = {}) =
    visibleLinks(image).asSequence().mapNotNull { uploadLink(it, organization) }.distinctBy { it.url }

private fun MessageBody.media(organization: String, image: (InlineImage) -> Unit = {}): List<Attachment> =
    uploads(organization, image).filter { it.isImage || it.isVideo }.toList()

const val PREVIEW_TIMEOUT_MS = 60_000L
internal const val INLINE_IMAGE_BYTES = 200 * 1024 * 1024
internal const val FULL_IMAGE_BYTES = 400 * 1024 * 1024

/** Run once with a private destination. Large previews must never pass through PreviewBuffer. */
typealias PreviewTransfer = suspend (OutputStream) -> Unit

internal suspend fun <T : Any> previewTimeout(block: suspend () -> T): T =
    withTimeoutOrNull(PREVIEW_TIMEOUT_MS) { block() } ?: throw ChatFailure(Problem.Network)

class PreviewLimitExceeded : Exception()

internal class PreviewBuffer(private val limit: Int = 8 * 1024 * 1024) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (count == limit) throw PreviewLimitExceeded()
        super.write(b)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > limit - count) throw PreviewLimitExceeded()
        super.write(bytes, offset, length)
    }
}

/** Enforce the limit even for chunked bodies and clients that never report progress. */
private class LimitedOutput(private val output: OutputStream, private var remaining: Int) : OutputStream() {
    override fun write(b: Int) {
        if (remaining == 0) throw PreviewLimitExceeded()
        output.write(b)
        remaining--
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > remaining) throw PreviewLimitExceeded()
        output.write(bytes, offset, length)
        remaining -= length
    }
}

data class DownloadPanel(
    val attachment: Attachment,
    val saving: Boolean = false,
    val bytes: Long = 0,
    val total: Long? = null,
    val saved: Boolean = false,
    val problem: Problem? = null,
    val playVideo: Boolean = false,
)

class Downloads(private val client: DownloadClient, private val scope: CoroutineScope) {
    private val thumbnails = Semaphore(2)
    val pendingThumbnailFormat get() = client.pendingThumbnailFormat
    val animatedThumbnailFormat get() = client.animatedThumbnailFormat

    // Share transfers only within this workspace, with the same concurrency budget as thumbnails.
    val svgPreviews = SmallImages(scope, capacity = 6) { path ->
        require(path.length <= 4096)
        val upload = requireNotNull(uploadPath(path))
        require(upload.url.length <= 4096 && upload.name.endsWith(".svg", ignoreCase = true))
        fetchPreview({
            val output = PreviewBuffer(svgByteLimit)
            transferPreview(upload, output, svgByteLimit)
            output
        }) { output ->
            withContext(Dispatchers.Default) { svgPreview(output.toByteArray()) }
        }
    }

    suspend fun <T> linkedMedia(media: LinkedMedia, decode: suspend (ByteArray) -> T): T =
        fetchPreview({ client.linkedMedia(media).checkedProxyBytes() }, decode)

    suspend fun <T> linkedGif(image: LinkedGif, decode: suspend (ByteArray) -> T): T =
        fetchPreview({ client.linkedGif(image).checkedProxyBytes() }, decode)

    private fun ByteArray.checkedProxyBytes(): ByteArray {
        if (size > LinkedMedia.BYTE_LIMIT) throw PreviewLimitExceeded()
        return this
    }

    // Include queueing in the network deadline. Keep the permit for decoding
    // so only two buffered inputs can be in use, even on a fast connection.
    private suspend fun <B : Any, T> fetchPreview(fetch: suspend () -> B, decode: suspend (B) -> T): T {
        var acquired = false
        try {
            val input = previewTimeout {
                thumbnails.acquire()
                acquired = true
                fetch()
            }
            currentCoroutineContext().ensureActive()
            return decode(input)
        } finally {
            if (acquired) thumbnails.release()
        }
    }

    fun <T : Any> smallImages(decode: suspend (ByteArray) -> T) = SmallImages(scope) { path ->
        thumbnails.withPermit {
            val output = PreviewBuffer(emojiByteLimit)
            when {
                isSenderAvatarPath(path) -> client.downloadSenderAvatar(path, output)
                CustomEmoji.isImagePath(path) -> client.downloadAvatar(path, output)
                else -> throw ChatFailure(Problem.Forbidden)
            }
            currentCoroutineContext().ensureActive()
            decode(output.toByteArray())
        }
    }

    suspend fun <T : Any> thumbnail(image: Thumbnail, decode: suspend (ByteArray) -> T): T = streamThumbnail(image) { write ->
        // Printing retains only small stills, and never falls back to the original.
        val output = PreviewBuffer(2 * 1024 * 1024)
        write(output)
        decode(output.toByteArray())
    }

    internal suspend fun <T : Any> streamThumbnail(image: Thumbnail, decode: suspend (PreviewTransfer) -> T): T = previewTimeout {
        if (image.pending) awaitThumbnail(image)
        thumbnails.withPermit {
            decode { output ->
                client.thumbnail(image, LimitedOutput(output, INLINE_IMAGE_BYTES))
                currentCoroutineContext().ensureActive()
            }
        }
    }

    fun <T : Any> inlineImages(cached: (String) -> T? = { null }, store: (String, T) -> Unit = { _, _ -> },
                               decode: suspend (PreviewTransfer, String) -> T) = InlineImages(scope, this, cached, store, decode)

    fun <T : Any> videoPreviews(cached: (String) -> T?, store: (String, T) -> Unit,
                                decode: suspend (ByteArray, Boolean) -> T) =
        VideoPreviews(scope, client, thumbnails, cached, store, decode)

    /** Hold a preview permit through decode. Only live rows may request the original. */
    internal suspend fun <T : Any> inlineOriginal(file: Attachment, decode: suspend (PreviewTransfer) -> T): T {
        require(file.isImage && previewUpload(file.url, "") == file)
        return thumbnails.withPermit {
            decode { output -> transferPreview(file, output, INLINE_IMAGE_BYTES) }
        }
    }

    // Rendering updates normally replace the placeholder. While waiting, let other previews
    // through and stop checking when the image leaves composition or the budget runs out.
    private suspend fun awaitThumbnail(image: Thumbnail) {
        for (wait in listOf(750L, 1500L, 3000L, 6000L)) {
            delay(wait)
            if (thumbnails.withPermit { client.thumbnailReady(image) }) return
        }
        throw ChatFailure(Problem.Server)
    }

    private val mutable = MutableStateFlow<DownloadPanel?>(null)
    val panel = mutable.asStateFlow()
    private var request: Job? = null

    fun open(attachment: Attachment) {
        if (mutable.value == null) mutable.value = DownloadPanel(attachment)
    }

    fun playVideo(file: Attachment) {
        require(file.isVideo && previewUpload(file.url, "") == file)
        if (mutable.value == null) mutable.value = DownloadPanel(file, playVideo = true)
    }

    fun playbackStarted(file: Attachment) {
        val panel = mutable.value ?: return
        if (panel.playVideo && panel.attachment == file) mutable.value = panel.copy(playVideo = false)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }

    fun switchMedia(attachment: Attachment) {
        if (mutable.value?.saving == false && (attachment.isImage || attachment.isVideo)) mutable.value = DownloadPanel(attachment)
    }

    /** Unlike Save file, playback and sharing create a bounded private copy. */
    suspend fun temporaryCopy(attachment: Attachment, output: OutputStream, progress: (Long, Long?) -> Unit = { _, _ -> }) {
        require(uploadLink(attachment.url, "")?.url == attachment.url)
        transferPreview(attachment, output, playbackLimitMiB * 1024 * 1024, progress)
    }

    /** The caller's lifetime controls the request, including when switching between images. */
    suspend fun preview(attachment: Attachment, output: OutputStream) {
        // The uploads list may supply a display name different from the path's final segment.
        require(attachment.isImage && uploadPath(attachment.url) != null)
        transferPreview(attachment, output, FULL_IMAGE_BYTES)
    }

    private suspend fun transferPreview(attachment: Attachment, output: OutputStream, limit: Int,
                                        progress: (Long, Long?) -> Unit = { _, _ -> }) = previewTimeout {
        val context = currentCoroutineContext()
        client.downloadPreview(attachment.url, LimitedOutput(output, limit)) { bytes, total ->
            context.ensureActive()
            if (total != null && total > limit) throw PreviewLimitExceeded()
            progress(bytes, total)
        }
        context.ensureActive()
    }

    fun save(openStream: () -> OutputStream) {
        val panel = mutable.value?.takeUnless { it.saving || it.saved } ?: return
        val active = DownloadPanel(panel.attachment, saving = true)
        mutable.value = active
        request = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    openStream().use { output ->
                        client.download(active.attachment.url, output) { bytes, total ->
                            ensureActive()
                            mutable.update { if (isActive && it?.saving == true) active.copy(bytes = bytes, total = total) else it }
                        }
                    }
                }
                ensureActive()
                mutable.value = DownloadPanel(active.attachment, saved = true)
            } catch (e: Exception) {
                ensureActive()
                mutable.value = DownloadPanel(active.attachment, problem = (e as? ChatFailure)?.problem ?: Problem.Storage)
            }
        }
    }
}
