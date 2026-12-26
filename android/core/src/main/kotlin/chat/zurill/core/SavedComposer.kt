package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

internal typealias OpenSavedComposer = (Conversation?, String, () -> String?, (String) -> Unit) -> SavedComposer

/** One opening of a server draft or scheduled message. Even reopening the same ID
 * gets fresh picker tokens, requests and panels. No tool writes a conversation draft. */
class SavedComposer internal constructor(
    client: ChatClient, private val scope: CoroutineScope, cache: WorkspaceCache,
    features: () -> SavedFeatures, private val workspace: () -> Workspace,
    private val checkPosting: suspend (Conversation) -> PostingIssue?,
    provider: GifPicker, options: CallOptions?, uploadsChanged: () -> Unit,
    val chat: Conversation?, text: String, private val current: () -> String?, private val update: (String) -> Unit,
) {
    private val mutable = MutableStateFlow(Selection(text, text.length))
    val selection = mutable.asStateFlow()
    private val visit = workspace().visit
    private var closed = false
    private var checking: Job? = null
    private var version = workspace().permissionVersion
    private val issue = MutableStateFlow<PostingIssue?>(null)
    val posting = issue.asStateFlow()

    private fun active() = !closed && scope.isActive && workspace().visit == visit && current() == mutable.value.text

    fun canAttach(): Boolean {
        val state = workspace()
        if (!active() || !state.mutesLoaded || issue.value != null) return false
        if (chat == null) return true // Unaddressed drafts belong to the account alone.
        return version == state.permissionVersion && state.postingIssue(chat) == null &&
            !chat.mutedDirect(state.mutedUsers) && state.topicIssue(chat) == null && chat.key !in state.topicMoves &&
            state.deletingTopic != chat.key
    }

    fun refreshPosting() {
        if (closed) return
        checking?.cancel()
        val state = workspace()
        version = state.permissionVersion
        if (chat == null || (state.screen as? Screen.Thread)?.chat?.key == chat.key) {
            issue.value = null
            return
        }
        issue.value = PostingIssue.Checking
        checking = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val result = try { checkPosting(chat) } catch (_: Exception) { PostingIssue.Retry }
            ensureActive()
            issue.value = result
        }
    }

    val uploads = MyUploads(client, scope, cache) { _, _, _ -> throw ChatFailure(Problem.Forbidden) }
    val snippets = Library(client, scope, features, cache) {}
    val calls = CallLinks(client, scope) { chat?.takeIf { canAttach() } }.also { it.configure(options) }
    val gifs = provider.forEditor { canAttach() && matches(it) }
    val tools = ComposerTools(client, scope, ::canAttach, { workspace().uploadLimitMiB }, append = {
        if (canAttach()) {
            // A cursor inside **bold** or a link must not split the Markdown across lines.
            val current = mutable.value
            val lineEnd = current.text.indexOf('\n', current.end).takeIf { end -> end >= 0 } ?: current.text.length
            replace(Selection(current.text, lineEnd).insertBlock(it))
        }
    }, uploadsChanged = uploadsChanged)

    init { refreshPosting() }

    internal val inUse get() = tools.inUse || uploads.state.value != null || snippets.state.value != null ||
        calls.editor.value != null || gifs.panel.value != null

    private fun matches(target: SnippetTarget) = target.visit == visit && target.selection == mutable.value
    fun pickSnippet(entry: SavedText.Snippet, target: SnippetTarget): Selection? =
        if (active() && matches(target)) snippets.pick(entry, target) else null

    fun attachUpload(file: OwnedFile) {
        val panel = uploads.state.value ?: return
        if (!canAttach() || panel.busy || panel.selected !== file) return
        uploads.close()
        tools.insert(file.attachment)
    }

    fun convertPaste(paste: PastedText) {
        val original = mutable.value
        if (original != paste.current || inUse) return
        tools.reviewPaste(PasteConversion(paste, { active() && mutable.value === original }, ::replace))
    }

    fun editable(expected: Selection) = active() && !inUse && mutable.value == expected

    fun change(next: Selection): Boolean {
        if (!active() || inUse) return false
        replace(next)
        return true
    }

    private fun replace(next: Selection) {
        val previous = mutable.value
        mutable.value = next
        if (previous.text != next.text) update(next.text)
    }

    internal fun apply(changes: Set<Change>, options: CallOptions?) {
        if (Change.AccessDenied in changes) {
            checking?.cancel()
            issue.value = PostingIssue.Unavailable
            tools.close()
            uploads.close()
            calls.close()
            snippets.close()
        } else {
            if (Change.Registered in changes || Change.Uploads in changes) uploads.invalidate()
            if (version != workspace().permissionVersion) refreshPosting()
        }
        calls.configure(options)
        gifs.apply(changes)
        snippets.apply(changes)
        tools.apply(changes)
    }

    internal fun close() {
        closed = true
        checking?.cancel()
        tools.close()
        uploads.close()
        calls.close()
        gifs.close()
        snippets.close()
    }
}
