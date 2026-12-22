package chat.rill.core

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
const val playbackLimitMiB = 128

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
            // MessageBody removes src beyond the per-message preview budget, including spinners.
            if (image.src.isBlank()) return null
            val file = previewUpload(image.original, organization)?.takeIf { it.isImage } ?: return null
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

private const val previewLimit = 8 * 1024 * 1024
private const val inlineOriginalLimit = 4 * 1024 * 1024

class PreviewLimitExceeded : Exception()

internal class PreviewBuffer(private val limit: Int = previewLimit) : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (count == limit) throw PreviewLimitExceeded()
        super.write(b)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > limit - count) throw PreviewLimitExceeded()
        super.write(bytes, offset, length)
    }
}

data class DownloadPanel(
    val attachment: Attachment,
    val saving: Boolean = false,
    val bytes: Long = 0,
    val total: Long? = null,
    val saved: Boolean = false,
    val problem: Problem? = null,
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
        thumbnails.withPermit {
            val output = PreviewBuffer(svgByteLimit)
            withTimeout(15_000) {
                client.download(upload.url, output) { _, total ->
                    ensureActive()
                    if (total != null && total > svgByteLimit) throw PreviewLimitExceeded()
                }
            }
            withContext(Dispatchers.Default) { svgPreview(output.toByteArray()) }
        }
    }

    suspend fun <T> linkedMedia(media: LinkedMedia, decode: suspend (ByteArray) -> T): T = thumbnails.withPermit {
        val bytes = client.linkedMedia(media)
        currentCoroutineContext().ensureActive()
        if (bytes.size > LinkedMedia.BYTE_LIMIT) throw PreviewLimitExceeded()
        decode(bytes)
    }

    suspend fun <T> linkedGif(image: LinkedGif, decode: suspend (ByteArray) -> T): T = thumbnails.withPermit {
        decode(client.linkedGif(image))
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

    suspend fun <T> thumbnail(image: Thumbnail, decode: suspend (ByteArray) -> T): T {
        if (image.pending) awaitThumbnail(image)
        return thumbnails.withPermit {
            val output = PreviewBuffer(2 * 1024 * 1024)
            client.thumbnail(image, output)
            currentCoroutineContext().ensureActive()
            decode(output.toByteArray())
        }
    }

    fun <T : Any> inlineImages(cached: (String) -> T? = { null }, store: (String, T) -> Unit = { _, _ -> },
                               decode: suspend (ByteArray, String) -> T) = InlineImages(scope, this, cached, store, decode)

    /** Hold a preview permit through decode. Only live rows may request the original. */
    internal suspend fun <T : Any> inlineOriginal(file: Attachment, decode: suspend (ByteArray) -> T): T {
        require(file.isImage && previewUpload(file.url, "") == file)
        return thumbnails.withPermit {
            val bytes = withContext(Dispatchers.IO) {
                withTimeoutOrNull(25_000) { preview(file, inlineOriginalLimit) } ?: throw ChatFailure(Problem.Network)
            }
            currentCoroutineContext().ensureActive()
            decode(bytes)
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
        val limit = playbackLimitMiB * 1024L * 1024L
        val context = currentCoroutineContext()
        val bounded = object : OutputStream() {
            var remaining = limit
            override fun write(b: Int) {
                if (remaining == 0L) throw PreviewLimitExceeded()
                output.write(b)
                remaining--
            }
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                if (length > remaining) throw PreviewLimitExceeded()
                output.write(bytes, offset, length)
                remaining -= length
            }
        }
        client.download(attachment.url, bounded) { bytes, total ->
            context.ensureActive()
            if (total != null && total > limit) throw PreviewLimitExceeded()
            progress(bytes, total)
        }
    }

    /** The caller's lifetime controls the request, including when switching between images. */
    suspend fun preview(attachment: Attachment): ByteArray = preview(attachment, previewLimit)

    private suspend fun preview(attachment: Attachment, limit: Int): ByteArray = withContext(Dispatchers.IO) {
        val output = PreviewBuffer(limit)
        client.download(attachment.url, output) { _, total ->
            ensureActive()
            if (total != null && total > limit) throw PreviewLimitExceeded()
        }
        output.toByteArray()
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
