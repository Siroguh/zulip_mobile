package chat.rill.core

import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

class Upload(val name: String, val mime: String?, val size: Long?, val open: () -> InputStream)

data class Attachment(val name: String, val url: String) {
    fun markdown(): String {
        val label = name.filterNot { it in "[]\\" || it.isISOControl() }.ifBlank { "file" }
        val path = url.replace(" ", "%20").replace("(", "%28").replace(")", "%29")
        return "[$label]($path)"
    }
}

data class OwnedFile(val id: Long, val attachment: Attachment, val size: Long, val created: Long, val uses: List<Long>)

interface ComposerClient {
    suspend fun render(text: String): String
    suspend fun upload(file: Upload): Attachment
    suspend fun files(): UploadSnapshot
    suspend fun removeFile(id: Long)
}

sealed interface ComposerPanel {
    data object Working : ComposerPanel
    data class Preview(val html: String, val widget: MessageWidget? = null) : ComposerPanel
    data class Failed(val problem: Problem) : ComposerPanel
}

/** Editing and file operations are scoped to one destination, independently of feed refreshes. */
class ComposerTools(
    private val client: ComposerClient,
    private val scope: CoroutineScope,
    private val canUpload: () -> Boolean,
    private val append: (String) -> Unit,
) {
    private val mutable = MutableStateFlow<ComposerPanel?>(null)
    val panel = mutable.asStateFlow()
    private val rules = MutableStateFlow(emptyList<Linkifier>())
    val linkifiers = rules.asStateFlow()
    internal fun apply(changes: Set<Change>) {
        val snapshot = changes.filterIsInstance<Change.Linkifiers>().singleOrNull()
        if (snapshot != null || Change.Registered in changes) rules.value = snapshot?.items.orEmpty()
    }
    private var request: Job? = null

    fun close() {
        request?.cancel()
        mutable.value = null
    }

    fun preview(text: String, editing: Boolean = false) = run {
        // A PATCH changes the Markdown, it cannot turn an ordinary message into a widget.
        val widget = if (editing) null else widgetCommand(text)
        ComposerPanel.Preview(if (widget == null) client.render(text) else "", widget)
    }

    fun insert(attachment: Attachment) {
        close()
        append(attachment.markdown())
    }

    fun upload(file: suspend () -> Upload) = run {
        if (!canUpload()) throw ChatFailure(Problem.Forbidden)
        val document = withContext(Dispatchers.IO) { file() }
        if (!canUpload()) throw ChatFailure(Problem.Forbidden)
        val result = client.upload(document)
        currentCoroutineContext().ensureActive()
        if (!canUpload()) throw ChatFailure(Problem.Forbidden)
        append(result.markdown())
        null
    }

    private fun run(block: suspend () -> ComposerPanel?) {
        if (mutable.value == ComposerPanel.Working) return
        mutable.value = ComposerPanel.Working
        request = scope.launch {
            try {
                val panel = block()
                ensureActive()
                mutable.value = panel
            } catch (e: Exception) {
                ensureActive()
                mutable.value = ComposerPanel.Failed((e as? ChatFailure)?.problem ?: Problem.Storage)
            }
        }
    }
}
