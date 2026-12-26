package chat.zurill.core

import kotlinx.coroutines.*

data class WorkspaceId(val origin: String, val userId: Long)

/** Only the visible workspace runs a foreground event queue. In-flight changes and
 * local drafts stay with their own store when another account becomes visible. */
class Workspaces(private val parent: CoroutineScope, private val reading: DeviceReading = DeviceReading(parent),
                 private val keys: KeyStorage? = null) {
    private class Entry(val scope: CoroutineScope, val store: WorkspaceStore)
    private val entries = mutableMapOf<WorkspaceId, Entry>()

    operator fun get(id: WorkspaceId): WorkspaceStore? = entries[id]?.store

    fun open(origin: String, client: ChatClient, storage: DraftStorage? = null, offline: OfflineStorage? = null,
             writer: WriterStorage? = null, feed: FeedStorage? = null, zones: ZoneDismissalStorage? = null,
             pins: ViewPinStorage? = null, clearAlerts: (AlertRemoval) -> Unit = {}): WorkspaceStore {
        val id = WorkspaceId(origin, client.me.id)
        return entries.getOrPut(id) {
            val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext.job))
            Entry(scope, WorkspaceStore(client, scope, reading, storage, offline, keys, writer, feed, zones, pins, clearAlerts))
        }.store
    }

    fun remove(id: WorkspaceId) {
        entries.remove(id)?.scope?.cancel()
    }
}
