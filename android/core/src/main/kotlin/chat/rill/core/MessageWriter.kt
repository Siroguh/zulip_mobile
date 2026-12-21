package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID

/** A separate credential, never passed to ChatClient or exposed in composer state. */
class WriterConnection(val origin: String, val token: String)

class WritingRequest(val destination: String, val label: String, val instruction: String,
                     val id: UUID = UUID.randomUUID(), val queued: Boolean = false, val result: String? = null) {
    fun accepted(text: String? = null) = WritingRequest(destination, label, instruction, id, true, text)
}

interface WritingService {
    suspend fun pair(link: String): WriterConnection
    suspend fun version(connection: WriterConnection): String
    suspend fun submit(connection: WriterConnection, request: WritingRequest)
    /** Null while queued or generating. Never return streamed or intermediate content. */
    suspend fun answer(connection: WriterConnection, request: WritingRequest): String?
}

class GenerationFailed : Exception()
class WritingSessionFailure : Exception()
class WriterStorage(val service: WritingService, val connection: WriterConnection? = null,
                    val request: WritingRequest? = null, val demo: Boolean = false,
                    val save: suspend (WriterConnection?, WritingRequest?) -> Unit)

enum class WritingIssue { Pair, PairRejected, PairNetwork, PairTls, Connection, Session, Generation, Storage, Test }
class PairingFailure(val issue: WritingIssue) : Exception()
data class WritingState(val origin: String?, val request: WritingRequest?, val saving: Boolean = false,
                        val issue: WritingIssue? = null, val version: String? = null)

/** One outstanding composition per account. Only the initial handoff needs to finish before leaving. */
class MessageWriter internal constructor(private val scope: CoroutineScope, storage: WriterStorage) {
    private val service = storage.service
    private val save = storage.save
    private var connection = storage.connection
    private val foreground = MutableStateFlow(false)
    private val mutable = MutableStateFlow(WritingState(connection?.origin, storage.request))
    val state = mutable.asStateFlow()
    val demo = storage.demo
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
        mutable.value = WritingState(next?.origin, request)
    }

    fun pair(link: String) {
        if (demo || mutable.value.request != null || mutable.value.saving) return
        mutable.update { it.copy(saving = true, issue = null) }
        work = scope.launch {
            try {
                persist(service.pair(link.trim()), null)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mutable.update { it.copy(saving = false, issue = (e as? PairingFailure)?.issue ?: WritingIssue.Pair) }
            }
        }
    }

    fun testConnection() {
        val server = connection ?: return
        if (demo || mutable.value.request != null || mutable.value.saving) return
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

    fun compose(chat: Conversation, instruction: String) {
        if (mutable.value.request != null || instruction.isBlank()) return
        val label = when (chat) {
            is Conversation.Thread -> "#${chat.channel.name} › ${chat.topic}"
            is Conversation.Direct -> chat.title
        }
        start(WritingRequest(chat.key, label, instruction))
    }

    fun retry() {
        val request = mutable.value.request ?: return
        if (request.result != null || work?.isActive == true) return
        if (mutable.value.issue == WritingIssue.Generation) {
            start(WritingRequest(request.destination, request.label, request.instruction))
        } else start(request)
    }

    private fun start(request: WritingRequest) {
        val server = connection ?: return
        if (mutable.value.saving) return
        mutable.update { it.copy(saving = request !== it.request, issue = null) }
        work = scope.launch {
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
                    val text = service.answer(server, request)
                    ensureActive()
                    if (text != null) {
                        persist(server, request.accepted(text))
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
    }

    fun discard(request: WritingRequest) {
        if (mutable.value.request === request) clear(connection)
    }

    fun disconnect() {
        if (mutable.value.request == null && !demo) clear(null)
    }

    private fun clear(next: WriterConnection?) {
        if (mutable.value.saving) return
        work?.cancel()
        mutable.update { it.copy(saving = true) }
        work = scope.launch { persist(next, null) }
    }
}
