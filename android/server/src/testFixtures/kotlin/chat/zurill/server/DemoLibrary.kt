package chat.zurill.server

import chat.zurill.core.*

internal class DemoLibrary : LibraryClient {
    private val entries = mutableListOf<SavedText>()
    private var nextId = 1L
    private var syncing = true

    fun sync(enabled: Boolean) {
        syncing = enabled
        if (!enabled) entries.removeAll { it is SavedText.Draft }
    }

    private fun checkAccess(kind: CollectionKind) {
        if (kind == CollectionKind.Drafts && !syncing) throw ChatFailure(Problem.Forbidden)
    }

    override suspend fun saved(kind: CollectionKind): List<SavedText> {
        checkAccess(kind)
        return entries.filter { it.kind == kind }
    }

    override suspend fun save(entry: SavedText): Long {
        checkAccess(entry.kind)
        val id = entry.id ?: nextId++
        entries.removeAll { it.id == id }
        entries.add(0, when (entry) {
            is SavedText.Draft -> entry.copy(id = id)
            is SavedText.Snippet -> entry.copy(id = id)
        })
        return id
    }

    override suspend fun delete(kind: CollectionKind, id: Long) {
        checkAccess(kind)
        entries.removeAll { it.kind == kind && it.id == id }
    }
}
