package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

private const val inlineLimit = 3

fun Message.inlineReactions() = !collapsed && reactions.size in 1..inlineLimit

fun Message.reactors(muted: Set<Long>): Map<Emoji, List<Long>> = if (collapsed) emptyMap() else
    reactions.filterNot { it.userId in muted }.groupBy { it.emoji.key }.values.associate { group ->
        group.first().emoji to group.map { it.userId }.distinct()
    }

data class ReactionNames(val people: Map<Long, Person> = emptyMap(), val loading: Boolean = false, val problem: Problem? = null)

/** Batch the names needed by visible small reactions and the open inspection only. */
class ReactionPeople(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow(ReactionNames())
    val state = mutable.asStateFlow()
    private var requested = emptySet<Long>()
    private var request: Job? = null
    private val cache = linkedMapOf<Long, Person?>()

    fun show(ids: Set<Long>) {
        if (ids == requested) return
        requested = ids
        resolve()
    }

    internal fun invalidate() {
        cache.clear()
        resolve()
    }

    private fun known() = requested.mapNotNull { if (it == client.me.id) client.me else cache[it] }.associateBy { it.id }

    fun resolve() {
        request?.cancel()
        val missing = requested - client.me.id - cache.keys
        mutable.value = ReactionNames(known(), loading = missing.isNotEmpty())
        if (missing.isEmpty()) return
        request = scope.launch {
            delay(120) // Skip rows passing through the viewport on a fling.
            try {
                val people = client.peopleById(missing).associateBy { it.id }
                ensureActive()
                for (id in missing) cache[id] = people[id]
                mutable.value = ReactionNames(known())
                if (cache.size > 512) cache.keys.retainAll(requested)
            } catch (e: ChatFailure) {
                ensureActive()
                mutable.value = ReactionNames(known(), problem = e.problem)
            }
        }
    }
}
