package chat.rill.server

import chat.rill.core.*

internal class DemoLibrary : LibraryClient {
    private val entries = mutableListOf<SavedText>()
    private var nextId = 1L

    override suspend fun saved(kind: CollectionKind) = entries.filter { it.kind == kind }

    override suspend fun save(entry: SavedText): Long {
        val id = entry.id ?: nextId++
        entries.removeAll { it.id == id }
        entries.add(0, when (entry) {
            is SavedText.Draft -> entry.copy(id = id)
            is SavedText.Snippet -> entry.copy(id = id)
        })
        return id
    }

    override suspend fun delete(kind: CollectionKind, id: Long) { entries.removeAll { it.kind == kind && it.id == id } }
}
