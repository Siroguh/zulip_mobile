package chat.zurill.core

import java.io.InputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

open class Upload(val name: String, val mime: String?, val size: Long?, val open: () -> InputStream)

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
    suspend fun renderAt(text: String, destination: Conversation?): String = render(text)
    suspend fun renderPreview(text: String, destination: Conversation?): String = renderAt(text, destination)
    suspend fun upload(file: Upload): Attachment
    fun resumable(file: Upload): UploadTransfer? = null
    suspend fun files(): UploadSnapshot
    suspend fun removeFile(id: Long)
}

/** An immutable checkpoint owned by this file review. Report a replacement on
 * the caller's dispatcher before each write so cancellation keeps the last safe offset. */
interface UploadTransfer {
    val confirmed: Long
    suspend fun transfer(progress: suspend (UploadTransfer) -> Unit): Attachment
}

sealed interface ComposerPanel {
    data object Working : ComposerPanel
    data object TooManyFiles : ComposerPanel
    class Files internal constructor(val files: List<SharedFile>, val uploading: Upload? = null, val problem: Problem? = null,
                                     internal val conversion: PasteConversion? = null) : ComposerPanel {
        val replacesPaste get() = conversion != null
        internal fun stopped(reason: Problem? = null) = Files(files.interrupted(uploading, reason), problem = reason, conversion = conversion)
    }
    data class Preview(val html: String, val widget: MessageWidget? = null, val action: Boolean = false) : ComposerPanel
    data class Failed(val problem: Problem) : ComposerPanel
}

/** Editing and file operations are scoped to one destination, independently of feed refreshes. */
class ComposerTools(
    private val client: ComposerClient,
    private val scope: CoroutineScope,
    private val canUpload: () -> Boolean,
    private val limit: () -> Int?,
    private val append: (String) -> Unit,
    private val uploadsChanged: () -> Unit = {},
) {
    private val mutable = MutableStateFlow<ComposerPanel?>(null)
    val panel = mutable.asStateFlow()
    private val rules = MutableStateFlow(emptyList<Linkifier>())
    private var previewSource: String? = null
    private var earlyEmbed: String? = null
    internal fun forgetPreview() {
        previewSource = null
        earlyEmbed = null
    }
    val linkifiers = rules.asStateFlow()
    internal fun apply(changes: Set<Change>) {
        val snapshot = changes.filterIsInstance<Change.Linkifiers>().singleOrNull()
        if (snapshot != null || Change.Registered in changes) rules.value = snapshot?.items.orEmpty()
        if (Change.Registered in changes || Change.Disconnected in changes || Change.AccessDenied in changes) return forgetPreview()
        val source = previewSource ?: return
        for (change in changes) if (change is Change.UrlEmbed && change.source == source) {
            when (val panel = mutable.value) {
                ComposerPanel.Working -> earlyEmbed = change.html
                is ComposerPanel.Preview -> mutable.value = panel.copy(html = change.html)
                else -> Unit
            }
        }
    }
    private var request: Job? = null
    private val access = FileAccess(scope)
    private var picker: String? = null
    internal val inUse get() = picker != null || mutable.value != null

    fun close() {
        request?.cancel()
        forgetPreview()
        picker = null
        mutable.value = null
        access.close()
    }

    /** A system picker can outlive the composer that launched it. The launch token
     * survives a rotation, but not navigation, account removal or process death. */
    fun startPicker(token: String, release: (() -> Unit)? = null): Boolean {
        if (picker != null || mutable.value != null || !scope.isActive || !canUpload() || limit() == 0) return false
        picker = token
        if (release != null) access.hold(release)
        return true
    }

    fun cancelPicker(token: String) {
        if (picker == token) close()
    }

    fun isPicking(token: String) = picker == token && scope.isActive

    fun picked(token: String, count: Int, reviewSingle: Boolean, document: suspend (Int) -> Upload) {
        if (picker != token) return
        picker = null
        if (count == 0 || !scope.isActive) close() else run { selection(count, reviewSingle, document) }
    }

    fun preview(text: String, editing: Boolean = false, destination: Conversation? = null) = run {
        // A PATCH changes the Markdown, it cannot turn an ordinary message into a widget.
        val widget = if (editing) null else widgetCommand(text)
        if (widget != null) return@run ComposerPanel.Preview("", widget)
        previewSource = text
        val initial = client.renderPreview(text, destination)
        currentCoroutineContext().ensureActive()
        // The event queue and the render request are independent; the event can arrive first.
        val html = earlyEmbed ?: initial
        earlyEmbed = null
        ComposerPanel.Preview(html, action = text.isActionMessage())
    }

    fun insert(attachment: Attachment) {
        close()
        append(attachment.markdown())
    }

    fun selectFiles(count: Int, reviewSingle: Boolean = false, release: (() -> Unit)? = null, document: suspend (Int) -> Upload) {
        if (picker != null || mutable.value == ComposerPanel.Working || mutable.value is ComposerPanel.Files || !scope.isActive) {
            release?.invoke()
            return
        }
        if (release != null) access.hold(release)
        run { selection(count, reviewSingle, document) }
    }

    private suspend fun selection(count: Int, reviewSingle: Boolean, document: suspend (Int) -> Upload): ComposerPanel? {
        if (count !in 1..MAX_UPLOAD_FILES) return ComposerPanel.TooManyFiles
        if (!canUpload()) throw ChatFailure(Problem.Forbidden)
        if (limit() == 0) throw ChatFailure(Problem.UploadSize)
        val files = readSelection(count, document)
        if (!canUpload()) throw ChatFailure(Problem.Forbidden)
        return if (count == 1 && !reviewSingle) transfer(files) else ComposerPanel.Files(files)
    }

    internal fun reviewPaste(conversion: PasteConversion) {
        if (mutable.value != null || !conversion.valid() || !canUpload() || limit() == 0) return
        run {
            val file = withContext(Dispatchers.Default) { conversion.paste.file() }
            if (!conversion.valid() || !canUpload()) throw ChatFailure(Problem.Forbidden)
            ComposerPanel.Files(listOf(SharedFile(file)), conversion = conversion)
        }
    }

    fun exclude(row: SharedFile) {
        val review = mutable.value as? ComposerPanel.Files ?: return
        if (review.uploading == null && review.files.size > 1 && review.files.any { it === row })
            mutable.value = ComposerPanel.Files(review.files - row)
    }

    fun upload(review: ComposerPanel.Files, confirmed: Boolean = false) {
        if (mutable.value !== review || review.uploading != null || !confirmed && review.files.any { it.uncertain }) return
        run { transfer(review.files, review.conversion) }
    }

    fun stop() {
        val review = mutable.value as? ComposerPanel.Files ?: return
        if (review.uploading == null) return
        request?.cancel()
        mutable.value = review.stopped()
    }

    private suspend fun transfer(files: List<SharedFile>, conversion: PasteConversion? = null): ComposerPanel? {
        fun check() { if (!canUpload() || conversion?.valid() == false) throw ChatFailure(Problem.Forbidden) }
        mutable.value = ComposerPanel.Files(files, conversion = conversion)
        val completed = client.uploadBatch(files, limit, ::check) { rows, uploading ->
            if (uploading == null || (mutable.value as? ComposerPanel.Files)?.uploading !== uploading) uploadsChanged()
            mutable.value = ComposerPanel.Files(rows, uploading, conversion = conversion)
        }
        check()
        if (conversion == null) append(completed.links()) else conversion.replace(conversion.paste.replace(completed.links()))
        return null
    }

    private fun run(block: suspend () -> ComposerPanel?) {
        if (picker != null || mutable.value == ComposerPanel.Working || (mutable.value as? ComposerPanel.Files)?.uploading != null) return
        forgetPreview()
        mutable.value = ComposerPanel.Working
        request = scope.launch {
            try {
                val panel = block()
                ensureActive()
                mutable.value = panel
            } catch (e: Exception) {
                ensureActive()
                forgetPreview()
                val problem = (e as? ChatFailure)?.problem ?: Problem.Storage
                mutable.value = (mutable.value as? ComposerPanel.Files)?.stopped(problem) ?: ComposerPanel.Failed(problem)
            }
            if (mutable.value !is ComposerPanel.Files) access.close()
        }
    }
}
