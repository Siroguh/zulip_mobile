package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class MutePanel(
    val directory: Map<Long, Person>? = null,
    val target: Person? = null,
    val mute: Boolean = false,
    val busy: Boolean = false,
    val problem: Problem? = null,
)

class UserMutes(private val client: ChatClient, private val scope: CoroutineScope,
                private val changed: (Set<Long>) -> Unit) {
    private val mutable = MutableStateFlow<MutePanel?>(null)
    val panel = mutable.asStateFlow()
    private var ids = emptySet<Long>()
    private var request: Job? = null
    private var writing = false
    private var pendingChanged = false

    internal fun apply(snapshot: Set<Long>) {
        val target = mutable.value?.target?.id
        if (writing && target != null && (target in snapshot) != (target in ids)) pendingChanged = true
        ids = snapshot - client.me.id
        changed(ids)
        val panel = mutable.value ?: return
        if (!writing && panel.target != null && (panel.target.id in ids) == panel.mute) back()
    }

    fun list() {
        if (writing) return
        request?.cancel()
        mutable.value = MutePanel(busy = true)
        request = scope.launch {
            try {
                val people = if (ids.isEmpty()) emptyList() else client.people()
                ensureActive()
                mutable.value = MutePanel(people.associateBy { it.id })
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = MutePanel(emptyMap(), problem = e.problem)
            }
        }
    }

    fun ask(person: Person) {
        if (writing || person.id == client.me.id) return
        request?.cancel()
        mutable.value = MutePanel(mutable.value?.directory, person, person.id !in ids)
    }

    fun back() {
        if (writing) return
        request?.cancel()
        val panel = mutable.value ?: return
        mutable.value = if (panel.target != null && panel.directory != null) MutePanel(panel.directory) else null
    }

    fun confirm() {
        val panel = mutable.value?.takeUnless { it.busy } ?: return
        val id = panel.target?.id ?: return
        pendingChanged = false
        writing = true
        mutable.value = panel.copy(busy = true, problem = null)
        scope.launch {
            try {
                client.muteUser(id, panel.mute)
                ensureActive()
                if (!pendingChanged) apply(if (panel.mute) ids + id else ids - id)
                mutable.value = panel.directory?.let { MutePanel(it) }
            } catch (e: ChatFailure) {
                mutable.value = panel.copy(problem = e.problem)
            } finally {
                writing = false
            }
        }
    }
}

fun Conversation.mutedDirect(muted: Set<Long>) = this is Conversation.Direct && people.singleOrNull()?.id in muted

internal fun Workspace.hideMutedDirects(): Boolean {
    if (mutedUsers.isEmpty()) return false
    val query = (screen as? Screen.Results)?.query ?: return true
    // A with: target overrides even an explicit dm: fallback, possibly with a different person.
    return query.followsMessage || query.terms.none { it.operator == "dm" && !it.negated }
}

fun Workspace.browsableMessages(): List<Message> =
    if (hideMutedDirects()) messages.filterNot { it.conversation.mutedDirect(mutedUsers) } else messages
