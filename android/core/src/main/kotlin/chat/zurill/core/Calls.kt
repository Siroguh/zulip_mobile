package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class CallProvider(val label: String, val named: Boolean = false) {
    Jitsi("Jitsi Meet"), Zoom("Zoom"), ZoomServer("Zoom"), BigBlueButton("BigBlueButton", true),
    Constructor("Constructor Groups"), Nextcloud("Nextcloud Talk", true), Webex("Webex"), GoogleMeet("Google Meet")
}

data class CallOptions(
    val provider: CallProvider,
    val voice: Boolean = false,
    val jitsi: String? = null,
    val authorization: String? = null,
    val connected: Boolean = true,
)

data class CallEditor(
    val name: String,
    val editing: Long?,
    val voice: Boolean = false,
    val busy: Boolean = false,
    val problem: Problem? = null,
    val url: String? = null,
)

/** A link belongs to the active editor. Navigation, dismiss and provider changes cancel creation. */
class CallLinks(private val client: ChatClient, private val scope: CoroutineScope, private val target: (Long?) -> Conversation?) {
    private val config = MutableStateFlow<CallOptions?>(null)
    val options = config.asStateFlow()
    private val mutable = MutableStateFlow<CallEditor?>(null)
    val editor = mutable.asStateFlow()
    val authorization get() = config.value?.authorization?.let { client.webOrigin + it }
    private var request: Job? = null

    internal fun configure(next: CallOptions?) {
        val previous = config.value
        if (previous == next) return
        if (next == null || previous?.copy(connected = next.connected) != next) close()
        else {
            request?.cancel()
            mutable.value = mutable.value?.copy(busy = false, problem = null, url = null)
        }
        config.value = next
    }

    fun open(editing: Long? = null) {
        if (config.value == null || mutable.value != null) return
        val chat = target(editing) ?: return
        val name = when (chat) {
            is Conversation.Thread -> "#${chat.channel.name}" + if (chat.topic.isBlank()) "" else " > ${chat.topic}"
            is Conversation.Direct -> chat.title
        }
        mutable.value = CallEditor(name, editing)
    }

    fun close() {
        request?.cancel()
        mutable.value = null
    }

    fun edit(name: String, voice: Boolean) {
        val current = mutable.value ?: return
        if (!current.busy && current.url == null && (!voice || config.value?.voice == true)) {
            mutable.value = current.copy(name = name, voice = voice, problem = null)
        }
    }

    fun create() {
        val options = config.value ?: return
        val current = mutable.value ?: return
        if (!options.connected || current.busy || current.url != null || (current.voice && !options.voice) ||
            (options.provider.named && current.name.isBlank())) return
        mutable.value = current.copy(busy = true, problem = null)
        request = scope.launch {
            try {
                if (target(current.editing) == null) throw ChatFailure(Problem.Forbidden)
                val url = client.createCall(options, current.name.trim(), current.voice)
                ensureActive()
                if (target(current.editing) == null) throw ChatFailure(Problem.Forbidden)
                mutable.value = current.copy(url = url, problem = null)
            } catch (failure: ChatFailure) {
                ensureActive()
                mutable.value = current.copy(problem = failure.problem)
            }
        }
    }
}

fun Selection.insertCall(label: String, url: String) = insertBlock(Attachment(label, url).markdown())
