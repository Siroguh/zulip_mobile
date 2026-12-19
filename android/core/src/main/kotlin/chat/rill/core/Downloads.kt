package chat.rill.core

import java.io.OutputStream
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
