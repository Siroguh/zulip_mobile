package chat.rill.core

import java.io.OutputStream
import java.io.ByteArrayOutputStream
import java.net.URI
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** A canonical upload path can be exchanged for short-lived access on this account only. */
fun uploadLink(href: String, organization: String): Attachment? {
    val link = runCatching { URI(href.replace(" ", "%20")) }.getOrNull() ?: return null
    if (link.isOpaque || link.userInfo != null) return null
    if (link.isAbsolute || link.rawAuthority != null) {
        if (!link.scheme.equals("https", true) || !link.rawAuthority.equals(organization, true)) return null
    }
    val path = link.rawPath ?: return null
    if (!path.startsWith("/user_uploads/") || path.contains("%2f", true)) return null
    val parts = link.path.removePrefix("/user_uploads/").split('/')
    if (parts.size < 2 || parts.first().toLongOrNull() == null || parts.any { part ->
            part.isBlank() || part == "." || part == ".." || part.any { it.isISOControl() || it == '\\' }
        }) return null
    return Attachment(parts.last(), path)
}

interface DownloadClient {
    suspend fun download(path: String, output: OutputStream, progress: (Long, Long?) -> Unit)
    suspend fun downloadAvatar(url: String, output: OutputStream)
}

private val imageTypes = setOf("png", "jpg", "jpeg", "gif", "webp", "avif", "heic", "heif", "bmp")
val Attachment.isImage get() = name.substringAfterLast('.', "").lowercase() in imageTypes

/** Do not include an unrevealed spoiler, collapsed message or muted sender in gallery navigation. */
fun Workspace.gallery(organization: String): List<Attachment> = messages.asSequence()
    .filter { !it.collapsed && it.sender.id !in mutedUsers && it.html.contains("/user_uploads/") }
    .flatMap { it.body.images(organization) }.distinctBy { it.url }.toList()

fun MessageBody.images(organization: String): List<Attachment> = buildList {
    fun collect(spans: List<Run>) {
        for (span in spans) {
            val file = uploadLink(span.href ?: continue, organization) ?: continue
            if (file.isImage) add(file)
        }
    }
    fun visit(blocks: List<Block>) {
        for (block in blocks) when (block) {
            is Block.Paragraph -> collect(block.spans)
            is Block.Quote -> visit(block.body)
            is Block.Item -> visit(block.body)
            is Block.Table -> block.rows.forEach { row -> row.forEach { collect(it.spans) } }
            else -> Unit
        }
    }
    visit(blocks)
}

private const val previewLimit = 8 * 1024 * 1024

class PreviewLimitExceeded : Exception()

internal class PreviewBuffer : ByteArrayOutputStream() {
    override fun write(b: Int) {
        if (count == previewLimit) throw PreviewLimitExceeded()
        super.write(b)
    }

    override fun write(bytes: ByteArray, offset: Int, length: Int) {
        if (length > previewLimit - count) throw PreviewLimitExceeded()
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

    fun switchImage(attachment: Attachment) {
        if (mutable.value?.saving == false && attachment.isImage) mutable.value = DownloadPanel(attachment)
    }

    /** The caller's lifetime controls the request, including when switching between images. */
    suspend fun preview(attachment: Attachment): ByteArray = withContext(Dispatchers.IO) {
        val output = PreviewBuffer()
        client.download(attachment.url, output) { _, total ->
            ensureActive()
            if (total != null && total > previewLimit) throw PreviewLimitExceeded()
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
