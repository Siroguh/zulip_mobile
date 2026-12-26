package chat.zurill.core

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class DraftRemovalTest {
    private val chat = Conversation.Thread(Channel(7, "Design"), "Layout")
    private val me = Person(1, "Me")
    private val dm = Conversation.Direct.of(listOf(Person(2, "Sam"), Person(3, "Alex")), me)
    private val first = SavedText.Draft(12, "one", chat, 124)
    private val second = SavedText.Draft(11, "two", dm, 123)
    private val third = SavedText.Draft(10, "three", null, 122)
    private val changed = setOf(Change.Saved(CollectionKind.Drafts))

    private inner class Client : LibraryClient {
        var rows = listOf(first, second, third)
        val deleted = mutableListOf<Long>()
        val writes = mutableListOf<SavedText.Draft>()
        var read: suspend () -> List<SavedText.Draft> = { rows }
        var remove: suspend (Long) -> Unit = { id -> rows = rows.filterNot { it.id == id } }
        override suspend fun saved(kind: CollectionKind) = rows
        override suspend fun draftSnapshot() = read()
        override suspend fun save(entry: SavedText): Long {
            val draft = entry as SavedText.Draft
            writes.add(draft)
            val id = draft.id ?: 50L
            rows = rows.filterNot { it.id == id } + draft.copy(id = id)
            return id
        }
        override suspend fun delete(kind: CollectionKind, id: Long) {
            assertEquals(CollectionKind.Drafts, kind)
            deleted.add(id)
            remove(id)
        }
    }

    private fun TestScope.open(client: Client): Library {
        val library = Library(client, this, { SavedFeatures(530) }) { error("No insertion") }
        library.open(CollectionKind.Drafts)
        runCurrent()
        return library
    }

    private fun Library.select(vararg ids: Long): DraftSelection {
        selectDrafts(state.value!!, ids.toSet())
        return state.value!!.draftSelection!!
    }

    @Test fun `select all excludes arrivals and a cancelled or superseded review cannot delete anything`() = runTest {
        val client = Client()
        val library = open(client)
        val old = library.select(12, 11)
        library.back()
        library.removeDrafts(old)
        val superseded = library.select(12, 11)
        val all = library.select(12, 11, 10)
        library.removeDrafts(superseded)
        val added = first.copy(id = 13)
        client.rows = listOf(added) + client.rows.reversed()
        library.apply(changed); runCurrent()
        assertSame(all, library.state.value!!.draftSelection)
        assertTrue(client.deleted.isEmpty())
        library.removeDrafts(all); library.removeDrafts(all); runCurrent()
        assertEquals(listOf(12L, 11L, 10L), client.deleted)
        assertEquals(listOf(added), library.state.value!!.entries)
        assertEquals(DraftRemoval(3, 3), library.state.value!!.draftRemoval)
        assertNull(library.state.value!!.draftSelection)
    }

    @Test fun `recheck every version before starting even for same second edits and case-only topic changes`() = runTest {
        for (replacement in listOf(first.copy(text = "different"), first.copy(timestamp = 125),
            first.copy(to = chat.copy(topic = "layout")), first.copy(to = chat.copy(channel = Channel(8, "Design"))),
            second.copy(to = Conversation.Direct.of(listOf(Person(2, "Sam")), me)))) {
            val client = Client()
            val library = open(client)
            val review = library.select(12, 11)
            client.rows = client.rows.map { if (it.id == replacement.id) replacement else it }
            library.removeDrafts(review); runCurrent()
            assertTrue(client.deleted.isEmpty())
            assertEquals(DraftRemoval(0, 2), library.state.value!!.draftRemoval)
            assertEquals(client.rows, library.state.value!!.entries)
        }
    }

    @Test fun `live edit cancels the review and an event overtaking a preflight invalidates its snapshot`() = runTest {
        val client = Client()
        val library = open(client)
        val old = library.select(11, 10)
        client.rows = listOf(first, second.copy(text = "edit"), third)
        library.apply(changed); runCurrent()
        assertNull(library.state.value!!.draftSelection)
        library.removeDrafts(old)
        client.read = {
            val before = client.rows
            client.rows = listOf(first, third)
            library.apply(changed)
            client.read = { client.rows }
            before
        }
        library.removeDrafts(library.select(11, 10)); runCurrent()
        assertTrue(client.deleted.isEmpty())
        assertEquals(listOf(first, third), library.state.value!!.entries)
    }

    @Test fun `lost acknowledgement reconciles once then a rejected deletion leaves the rest untouched`() = runTest {
        val client = Client()
        val library = open(client)
        client.read = {
            client.rows.map { if (it.id == 11L) it.copy(to = Conversation.Direct.of(dm.people.reversed(), me)) else it }
        }
        client.remove = { id ->
            if (id == 12L) client.rows = client.rows.drop(1)
            library.apply(changed)
            throw ChatFailure(Problem.Network)
        }
        library.removeDrafts(library.select(12, 11, 10)); runCurrent()
        assertEquals(listOf(12L, 11L), client.deleted)
        assertEquals(DraftRemoval(1, 3), library.state.value!!.draftRemoval)
        assertEquals(listOf(second, third), library.state.value!!.entries)
        library.apply(changed); runCurrent()
        assertEquals(2, client.deleted.size)
    }

    @Test fun `changed remaining version or invalid readback stops the batch after one request`() = runTest {
        for (duplicate in listOf(false, true)) {
            val client = Client()
            val library = open(client)
            client.remove = {
                client.rows = listOf(second.copy(timestamp = 127), third)
                if (duplicate) client.read = { client.rows + third }
            }
            library.removeDrafts(library.select(12, 11)); runCurrent()
            assertEquals(listOf(12L), client.deleted)
            assertEquals(DraftRemoval(if (duplicate) 0 else 1, 2), library.state.value!!.draftRemoval)
            assertEquals(client.rows, library.state.value!!.entries)
        }
    }

    @Test fun `closing resetting and reconnecting stop further requests even with a late response`() = runTest {
        for (cancel in listOf<(Library) -> Unit>({ it.back() }, { it.draftsDisabled() }, { it.apply(setOf(Change.Registered)) })) {
            val client = Client()
            val library = open(client)
            val gate = CompletableDeferred<Unit>()
            client.remove = {
                client.rows = client.rows.drop(1)
                withContext(NonCancellable) { gate.await() }
            }
            library.removeDrafts(library.select(12, 11)); runCurrent()
            cancel(library)
            library.open(CollectionKind.Drafts); runCurrent()
            val reopened = library.state.value
            gate.complete(Unit); runCurrent()
            assertEquals(listOf(12L), client.deleted)
            assertSame(reopened, library.state.value)
            assertEquals(listOf(second, third), reopened!!.entries)
        }
    }

    @Test fun `linked edits and matching unsynced text survive while unrelated replies continue syncing`() = runTest {
        val client = Client()
        val preferences = MutableStateFlow(PreferenceState(mapOf(Preference.DraftSync to Setting.Toggle(true)), featureLevel = 530))
        var disk = emptyList<LocalDraft>()
        val drafts = LocalDrafts(this, DraftStorage(disk) { disk = it })
        lateinit var sync: ComposerDraftSync
        val library = Library(client, this, { preferences.value.savedFeatures }, draftsChanged = { sync.refresh() },
            prepareRemoval = { sync.prepareRemoval(it) }) {}
        sync = ComposerDraftSync(client, drafts, preferences, library, { true }) {}
        sync.connect(Any())
        val job = launch { sync.watch() }
        drafts.openServer(chat, first)
        drafts.edit(chat, "keep my edits", synchronize = true)
        drafts.edit(dm, second.text, synchronize = true)
        drafts.editOffline(chat, "offline reply")
        val other = chat.copy(topic = "Other")
        drafts.edit(other, "unrelated", synchronize = true)
        library.open(CollectionKind.Drafts); runCurrent()
        val gate = CompletableDeferred<Unit>()
        client.remove = { id ->
            gate.await()
            client.rows = client.rows.filterNot { it.id == id }
        }
        library.removeDrafts(library.select(12, 11)); advanceUntilIdle()
        assertEquals("unrelated", client.writes.single().text)
        drafts.edit(chat, "latest local edit", synchronize = true)
        gate.complete(Unit); advanceUntilIdle()
        assertEquals(listOf(12L, 11L), client.deleted)
        assertEquals("latest local edit", drafts[chat.key]?.text)
        assertEquals("offline reply", disk.single { it.offline }.text)
        assertEquals(second.text, disk.single { it.key == dm.key }.text)
        assertNull(disk.single { it.key == dm.key }.sync)
        assertEquals(DraftSyncIssue.Conflict, sync.problems.value.values.single())
        assertEquals(listOf("unrelated"), client.writes.map { it.text })
        assertTrue(preferences.value.syncComposer)
        job.cancelAndJoin()
    }
}
