package chat.zurill.core

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/** Access only the local drafts of the account that supplied this snapshot. No ChatClient. */
class OfflineReplies internal constructor(
    private val drafts: LocalDrafts,
    private val current: () -> OfflineCopy?,
    private val now: () -> Long = { System.currentTimeMillis() / 1000 },
) {
    constructor(scope: CoroutineScope, storage: DraftStorage, copy: OfflineCopy) :
        this(LocalDrafts(scope, storage), { copy })

    fun text(key: String) = drafts.state.map { items ->
        items.firstOrNull { it.offline && it.chat.key == key }?.text.orEmpty()
    }.distinctUntilChanged()
    val failed = drafts.writer.failure
    fun retry() = drafts.writer.retry()
    suspend fun flush() {
        retry()
        drafts.writer.flush()
        if (failed.value) throw ChatFailure(Problem.Storage)
    }

    fun edit(copy: OfflineCopy, key: String, text: String) {
        if (current() !== copy || !copy.available(now())) return
        val chat = copy.destinations[key] ?: return
        if (chat.key != key || copy.rows.none { it.key == key }) return
        drafts.editOffline(chat, text)
    }
}
