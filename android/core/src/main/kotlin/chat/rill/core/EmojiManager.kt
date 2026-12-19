package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

enum class LegacyEmojiPolicy { Members, Admins, FullMembers, Moderators }

const val emojiByteLimit = 5 * 1024 * 1024

interface EmojiClient {
    suspend fun customEmoji(): Map<String, CustomEmoji>
    suspend fun currentRole(): UserRole
    suspend fun uploadEmoji(name: String, file: Upload)
    suspend fun deactivateEmoji(name: String)
}

fun emojiName(input: String) = input.trim().lowercase().replace(' ', '_')
private val emojiPattern = Regex("[a-z0-9_-]*[a-z0-9]")
fun validEmojiName(name: String) = emojiPattern.matches(name)

data class EmojiPanel(
    val admin: Boolean = false, val canUpload: Boolean = false, val adding: Boolean = false,
    val removing: CustomEmoji? = null, val loading: Boolean = false, val saving: Boolean = false,
    val problem: Problem? = null,
) {
    fun canRemove(item: CustomEmoji, me: Long) = !item.inactive && (admin || item.author == me) && validEmojiName(item.name)
}

class EmojiManager(private val client: ChatClient, private val scope: CoroutineScope) {
    private val items = MutableStateFlow(EmojiCatalog())
    val catalog = items.asStateFlow()
    private val mutable = MutableStateFlow<EmojiPanel?>(null)
    val panel = mutable.asStateFlow()
    private var current by mutable::value
    private var policy: Change.EmojiPolicy? = null
    private var load: Job? = null
    private var revision = 0L
    private var permissionsChanged = false

    private fun replace(snapshot: Map<String, CustomEmoji>) {
        revision++
        items.value = EmojiCatalog(snapshot)
        val state = current ?: return
        val selected = state.removing ?: return
        if (!state.saving && items.value.names[selected.name] != selected) current = state.copy(removing = null, problem = null)
    }

    internal fun apply(changes: Set<Change>) {
        changes.filterIsInstance<Change.EmojiList>().singleOrNull()?.let { replace(it.items) }
        val permissions = changes.filterIsInstance<Change.EmojiPolicy>().singleOrNull()
        if (permissions != null || Change.Registered in changes) policy = permissions
        if (permissions != null || Change.Registered in changes || Change.Groups in changes || Change.People in changes) {
            if (current?.saving == true) permissionsChanged = true else refresh()
        }
    }

    private suspend fun allowed(role: UserRole): Boolean {
        if (role == UserRole.Guest || role == UserRole.Bot || role == UserRole.Unknown) return false
        val rule = policy ?: return false
        val me = client.me.id
        val group = rule.group
        if (group != null) {
            if (me in group.users) return true
            if (group.groups.isEmpty()) return false
            return GroupDirectory(client.groups().associateBy { it.id }, emptyList()).allows(group, me)
        }
        val admin = role == UserRole.Administrator || role == UserRole.Owner
        return when (rule.legacy) {
            LegacyEmojiPolicy.Members -> true
            LegacyEmojiPolicy.Admins -> admin
            LegacyEmojiPolicy.Moderators -> admin || role == UserRole.Moderator
            LegacyEmojiPolicy.FullMembers -> admin || role == UserRole.Moderator || client.groups().any {
                it.system && it.name == "role:fullmembers" && me in it.members
            }
            null -> false
        }
    }

    fun open() {
        if (current != null) return
        current = EmojiPanel()
        refresh()
    }

    fun refresh() = reload(null)

    private fun reload(problem: Problem?) {
        val state = current?.takeUnless { it.saving } ?: return
        load?.cancel()
        current = state.copy(loading = true, problem = problem)
        val start = revision
        load = scope.launch {
            try {
                val snapshot = client.customEmoji()
                ensureActive()
                if (start == revision) replace(snapshot)
                val role = client.currentRole()
                val upload = allowed(role)
                ensureActive()
                val next = current?.copy(loading = false, admin = role == UserRole.Administrator || role == UserRole.Owner,
                    canUpload = upload) ?: return@launch
                current = next.copy(removing = next.removing?.takeIf { next.canRemove(it, client.me.id) })
            } catch (e: ChatFailure) {
                ensureActive()
                current = current?.copy(loading = false, admin = false, canUpload = false, removing = null, problem = e.problem)
            }
        }
    }

    fun close() {
        if (current?.saving == true) return
        load?.cancel()
        current = null
    }

    fun back() {
        val state = current?.takeUnless { it.saving } ?: return
        if (!state.adding && state.removing == null) close()
        else current = state.copy(adding = false, removing = null, problem = null)
    }

    private fun ready() = current?.takeUnless { it.saving || it.loading }

    fun add() {
        val state = ready() ?: return
        if (state.canUpload) current = state.copy(adding = true, problem = null)
    }

    fun remove(item: CustomEmoji) {
        val state = ready() ?: return
        if (state.canRemove(item, client.me.id) && items.value.names[item.name] == item) current = state.copy(removing = item, problem = null)
    }

    fun upload(input: String, file: Upload) {
        val state = ready() ?: return
        val name = emojiName(input)
        if (!state.adding || !state.canUpload || !validEmojiName(name) || name in items.value.names) return
        save(state) { client.uploadEmoji(name, file) }
    }

    fun confirmRemoval() {
        val state = ready() ?: return
        val item = state.removing ?: return
        if (!state.canRemove(item, client.me.id)) return
        save(state) {
            // DELETE uses a reusable name rather than the immutable ID displayed in the prompt.
            val fresh = client.customEmoji()
            if (fresh[item.id] == item && items.value.names[item.name] == item) client.deactivateEmoji(item.name)
        }
    }

    private fun save(state: EmojiPanel, write: suspend () -> Unit) {
        permissionsChanged = false
        current = state.copy(saving = true, problem = null)
        scope.launch {
            try {
                write()
                ensureActive()
                current = EmojiPanel()
                refresh()
            } catch (e: ChatFailure) {
                ensureActive()
                val selected = state.removing?.takeIf { items.value.names[it.name] == it }
                current = state.copy(removing = selected, problem = e.problem)
                if (permissionsChanged) reload(e.problem)
            }
        }
    }
}
