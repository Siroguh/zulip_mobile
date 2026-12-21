package chat.rill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun Set<Change>.affectDirectory() = Change.Registered in this || Change.People in this ||
    Change.AccountChanged in this || Change.Channels in this || Change.Groups in this || any { it is Change.Subscriptions }

internal suspend fun List<Person>.orderedPeople(exclude: Set<Long> = emptySet(), self: Long? = null): List<Person> {
    fun sort() = (if (exclude.isEmpty() && self == null) this else filterNot { it.id == self || it.id in exclude })
        .sortedWith(compareBy<Person, String>(String.CASE_INSENSITIVE_ORDER) { it.name }.thenBy { it.id })
    return if (size < 512) sort() else withContext(Dispatchers.Default) { sort() }
}

/** Active names and IDs for browsing only. Never reuse these rows to authorize a
 * destination, resolve historical senders or replace profile-aware mention data. */
internal class ActivePeople(private val connected: () -> Boolean) {
    var cached: List<Person>? = null
        private set
    private var request = Mutex()

    fun clear() {
        cached = null
        // A new queue needn't wait for the previous queue's request to finish.
        request = Mutex()
    }

    suspend fun load(client: ChatClient): List<Person> {
        val started = request
        return started.withLock {
            if (started !== request) throw ChatFailure(Problem.Network)
            cached?.let { return@withLock it }
            val rows = client.people()
            currentCoroutineContext().ensureActive()
            val people = rows.orderedPeople()
            if (started !== request) throw ChatFailure(Problem.Network)
            if (connected()) cached = people
            people
        }
    }
}
