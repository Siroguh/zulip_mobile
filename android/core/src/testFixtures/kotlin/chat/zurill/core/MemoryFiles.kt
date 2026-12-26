package chat.zurill.core

import java.util.UUID

/** Tests and the local workspace have no encrypted account slot. */
class MemoryFiles : OfflineFiles {
    private val data = mutableMapOf<UUID, ByteArray>()
    override suspend fun put(blob: OfflineBlob, bytes: ByteArray) { data[blob.id] = bytes }
    override suspend fun read(blob: OfflineBlob) = requireNotNull(data[blob.id]).copyOf()
    override suspend fun retain(ids: Set<UUID>) { data.keys.retainAll(ids) }
}
