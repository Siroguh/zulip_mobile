package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

data class DefaultChannel(val channel: Channel, val webPublic: Boolean, val selected: Boolean)

data class DefaultChannelPanel(
    val items: List<DefaultChannel> = emptyList(), val admin: Boolean = false,
    val review: DefaultChannel? = null, val loading: Boolean = false, val saving: Boolean = false,
    val problem: Problem? = null, val failed: Problem? = null,
) {
    fun canChange(item: DefaultChannel) = admin && !loading && !saving && problem == null && !item.channel.private && item in items
}

/** Organization defaults are independent of personal channel subscriptions. */
class DefaultChannels(private val client: ChatClient, private val scope: CoroutineScope) {
    private val mutable = MutableStateFlow<DefaultChannelPanel?>(null)
    val state = mutable.asStateFlow()
    private var request: Job? = null
    private var stale = false

    internal fun apply(changes: Set<Change>) {
        val panel = mutable.value ?: return
        if (Change.Registered !in changes && Change.DefaultChannels !in changes && Change.Channels !in changes &&
            Change.AccountChanged !in changes && Change.People !in changes) return
        if (panel.loading || panel.saving) stale = true else open()
    }

    fun open() {
        val panel = mutable.value ?: DefaultChannelPanel()
        if (panel.loading || panel.saving) return
        mutable.value = panel.copy(loading = true, problem = null)
        request = scope.launch { refresh() }
    }

    private suspend fun refresh() {
        do {
            stale = false
            val panel = mutable.value ?: return
            val updated = try {
                val admin = client.currentRole() in setOf(UserRole.Owner, UserRole.Administrator)
                val items = client.defaultChannels().filter { !it.channel.private && (admin || it.selected) }
                    .sortedWith(compareByDescending<DefaultChannel> { it.selected }.thenBy { it.channel.name.lowercase() })
                val review = panel.review?.takeIf { admin && it in items }
                DefaultChannelPanel(items, admin, review, failed = panel.failed.takeIf { review != null })
            } catch (failure: ChatFailure) {
                DefaultChannelPanel(problem = failure.problem)
            }
            currentCoroutineContext().ensureActive()
            if (!stale) mutable.value = updated
        } while (stale)
    }

    fun review(item: DefaultChannel) {
        val panel = mutable.value ?: return
        if (panel.review == null && panel.canChange(item)) mutable.value = panel.copy(review = item)
    }

    fun confirm() {
        val panel = mutable.value ?: return
        val item = panel.review ?: return
        if (!panel.canChange(item)) return
        mutable.value = panel.copy(saving = true, failed = null)
        request = scope.launch {
            val failure = try {
                client.setDefaultChannel(item.channel.id, !item.selected)
                null
            } catch (failure: ChatFailure) { failure.problem }
            ensureActive()
            // Reconcile even if the response was lost. Keep a failed review only if it still applies.
            mutable.value = panel.copy(loading = true, review = item.takeIf { failure != null }, failed = failure)
            refresh()
        }
    }

    fun back() {
        val panel = mutable.value ?: return
        if (panel.saving) return
        if (panel.review != null) {
            mutable.value = panel.copy(review = null, failed = null)
            if (panel.loading) stale = true
        } else {
            request?.cancel()
            mutable.value = null
        }
    }
}
