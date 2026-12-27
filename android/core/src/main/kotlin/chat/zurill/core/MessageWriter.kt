package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Collections
import java.util.UUID

/** This component is also used literally in an OpenCode permission pattern. */
class WriterWorkspace private constructor(val username: String) {
    val directory = "/home/$username/zulip-opencode"

    companion object {
        private val simpleName = Regex("[A-Za-z_][A-Za-z0-9_-]{0,31}")
        fun from(username: String): WriterWorkspace? = username.takeIf(simpleName::matches)?.let(::WriterWorkspace)
    }
}

/** A separate credential, never passed to ChatClient or exposed in composer state.
 * A saved connection without a workspace must be configured before any remote use. */
class WriterConnection(val origin: String, val token: String, val workspace: WriterWorkspace?)

const val WRITING_FILE_LIMIT = 6
const val WRITING_BYTE_LIMIT = 8 * 1024 * 1024
private const val MIME_PART = "[a-zA-Z0-9][a-zA-Z0-9!#$&^_.+-]{0,126}"
private val writingMime = Regex("$MIME_PART/$MIME_PART")
private val unsafeName = Regex("""[/\\:<>"|?*\p{Cc}\p{Cf}\p{Cs}\p{Zl}\p{Zp}]""")

/** A snapshot, independent of both a temporary picker grant and a mutable service response. */
class WritingFile(val name: String, val mime: String, bytes: ByteArray) {
    init {
        require(name.length in 1..255 && name.trim() == name && !name.endsWith('.') &&
            !unsafeName.containsMatchIn(name) && name.toByteArray().size <= 255)
        require(writingMime.matches(mime) && bytes.size <= WRITING_BYTE_LIMIT)
    }
    private val content = bytes.copyOf()
    val size get() = content.size
    fun bytes() = content.copyOf()
    fun upload() = Upload(name, mime, size.toLong()) { bytes().inputStream() }
}

private fun List<WritingFile>.withinLimits() = size <= WRITING_FILE_LIMIT && sumOf { it.size } <= WRITING_BYTE_LIMIT
private fun List<WritingFile>.snapshot(): List<WritingFile> {
    require(withinLimits())
    return Collections.unmodifiableList(toList())
}

class WritingAnswer(val text: String, files: List<WritingFile> = emptyList(), val omitted: Boolean = false) {
    val files = files.snapshot()
}

class WritingRequest(val destination: String, val label: String, val instruction: String,
                     val id: UUID = UUID.randomUUID(), val queued: Boolean = false, val result: String? = null,
                     inputs: List<WritingFile> = emptyList(), outputs: List<WritingFile> = emptyList(), val omitted: Boolean = false) {
    val inputs = inputs.snapshot()
    val outputs = outputs.snapshot()
    fun accepted(text: String? = null) = WritingRequest(destination, label, instruction, id, true, text, inputs)
    internal fun completed(answer: WritingAnswer) = WritingRequest(destination, label, instruction, id, true,
        answer.text.ifBlank { "" }, inputs, answer.files, answer.omitted)
}

interface WritingService {
    suspend fun pair(link: String, workspace: WriterWorkspace): WriterConnection
    suspend fun version(connection: WriterConnection): String
    suspend fun submit(connection: WriterConnection, request: WritingRequest)
    /** Null while queued or generating. Never return streamed or intermediate content. */
    suspend fun answer(connection: WriterConnection, request: WritingRequest): String?
    suspend fun answerWithFiles(connection: WriterConnection, request: WritingRequest): WritingAnswer? =
        answer(connection, request)?.let { WritingAnswer(it) }
}

class GenerationFailed : Exception()
class WritingSessionFailure : Exception()
class WriterStorage(val service: WritingService, val connection: WriterConnection? = null,
                    val request: WritingRequest? = null,
                    val save: suspend (WriterConnection?, WritingRequest?) -> Unit)

enum class WritingIssue { Pair, PairRejected, PairNetwork, PairTls, Connection, Session, Generation, Storage, Test }
class PairingFailure(val issue: WritingIssue) : Exception()
data class WritingState(val origin: String?, val request: WritingRequest?, val needsWorkspace: Boolean, val saving: Boolean = false,
                        val issue: WritingIssue? = null, val version: String? = null)

private fun WriterConnection?.writingState(request: WritingRequest?) =
    WritingState(this?.origin, request, needsWorkspace = this != null && workspace == null)

/** One outstanding composition per account. Only the initial handoff needs to finish before leaving. */
class MessageWriter internal constructor(private val scope: CoroutineScope, storage: WriterStorage) {
    private val service = storage.service
    private val save = storage.save
    private var connection = storage.connection
    private val foreground = MutableStateFlow(false)
    private val mutable = MutableStateFlow(connection.writingState(storage.request))
    val state = mutable.asStateFlow()
    private var work: Job? = null

    fun visible(visible: Boolean) {
        foreground.value = visible
        val current = mutable.value
        if (visible && work?.isActive != true && current.request != null && current.request.result == null &&
            current.issue in listOf(null, WritingIssue.Connection)) retry()
    }

    private suspend fun persist(next: WriterConnection?, request: WritingRequest?) {
        mutable.update { it.copy(saving = true) }
        try {
            save(next, request)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            mutable.update { it.copy(saving = false, issue = WritingIssue.Storage) }
            throw CancellationException("Could not save composition")
        }
        connection = next
        mutable.value = next.writingState(request)
    }

    fun setWorkspace(workspace: WriterWorkspace) {
        val saved = connection ?: return
        if (saved.workspace != null || mutable.value.saving) return
        val bound = WriterConnection(saved.origin, saved.token, workspace)
        val pending = mutable.value.request
        mutable.update { it.copy(saving = true, issue = null) }
        work = scope.launch {
            persist(bound, pending)
            if (foreground.value && pending != null && pending.result == null) process(bound, pending)
        }
    }

    fun pair(link: String, workspace: WriterWorkspace) {
        if (mutable.value.request != null || mutable.value.saving) return
        mutable.update { it.copy(saving = true, issue = null) }
        work = scope.launch {
            try {
                val paired = service.pair(link.trim(), workspace)
                check(paired.workspace?.directory == workspace.directory)
                persist(paired, null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(saving = false, issue = (e as? PairingFailure)?.issue ?: WritingIssue.Pair) }
            }
        }
    }

    fun testConnection() {
        val server = connection ?: return
        if (server.workspace == null || mutable.value.request != null || mutable.value.saving) return
        mutable.update { it.copy(saving = true, version = null, issue = null) }
        work = scope.launch {
            try {
                val version = service.version(server)
                mutable.update { it.copy(saving = false, version = version) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                mutable.update { it.copy(saving = false, issue = WritingIssue.Test) }
            }
        }
    }

    fun compose(chat: Conversation, instruction: String, inputs: List<WritingFile> = emptyList()) {
        if (mutable.value.request != null || instruction.isBlank() && inputs.isEmpty() || !inputs.withinLimits()) return
        val label = when (chat) {
            is Conversation.Thread -> "#${chat.channel.name} › ${chat.topic}"
            is Conversation.Direct -> chat.title
        }
        start(WritingRequest(chat.key, label, instruction, inputs = inputs))
    }

    fun retry() {
        val request = mutable.value.request ?: return
        if (request.result != null || work?.isActive == true) return
        if (mutable.value.issue == WritingIssue.Generation) {
            start(WritingRequest(request.destination, request.label, request.instruction, inputs = request.inputs))
        } else start(request)
    }

    private fun start(request: WritingRequest) {
        val server = connection ?: return
        if (server.workspace == null || mutable.value.saving) return
        mutable.update { it.copy(saving = request !== it.request, issue = null) }
        work = scope.launch { process(server, request) }
    }

    private suspend fun CoroutineScope.process(server: WriterConnection, request: WritingRequest) {
        try {
            // A lost acknowledgement can be retried with the same session and prompt IDs.
            if (request !== mutable.value.request) persist(server, request)
            if (!request.queued) {
                service.submit(server, request)
                ensureActive()
                persist(server, request.accepted())
            }
            var interval = 1500L
            while (isActive) {
                foreground.first { it }
                val answer = service.answerWithFiles(server, request)
                ensureActive()
                if (answer != null) {
                    if (answer.text.isBlank() && answer.files.isEmpty()) throw GenerationFailed()
                    persist(server, request.completed(answer))
                    break
                }
                withTimeoutOrNull(interval) { foreground.first { !it } }
                interval = (interval * 2).coerceAtMost(10000L)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ensureActive()
            val issue = when (e) {
                is GenerationFailed -> WritingIssue.Generation
                is WritingSessionFailure -> WritingIssue.Session
                else -> WritingIssue.Connection
            }
            mutable.update { it.copy(issue = issue) }
        }
    }

    fun discard(request: WritingRequest) {
        if (mutable.value.request === request) clear(connection)
    }

    fun disconnect() {
        if (mutable.value.request == null) clear(null)
    }

    private fun clear(next: WriterConnection?) {
        if (mutable.value.saving) return
        work?.cancel()
        mutable.update { it.copy(saving = true) }
        work = scope.launch { persist(next, null) }
    }
}
