package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class MessageRenderingTest {
    private val chat = Conversation.Thread(Channel(10, "design"), "Layout")
    private val row = Message(10, Person(1, "Alex"), chat, 1, "<p><strong>Heading</strong></p>", true)

    @Test fun `single message events locate the row without rebuilding unrelated history`() {
        val reaction = Reaction(Emoji("wave"), 2)
        val pages = List(10_000) { row.copy(id = it * 2L + 1) }
        var reads = 0
        val window = object : AbstractList<Message>() {
            override val size get() = pages.size
            override fun get(index: Int): Message {
                check(++reads <= 20)
                return pages[index]
            }
        }
        for (event in listOf(MessageUpdate.React(6200, reaction, true), MessageUpdate.React(6201, reaction, false),
            MessageUpdate.Flags(setOf(6201), MessageUpdate.Flag.Read, false), MessageUpdate.Flags(setOf(6200), MessageUpdate.Flag.Starred, true),
            MessageUpdate.New(pages[3100]))) {
            reads = 0
            assertSame(window, window.updated(Feed.Recent, listOf(event), true))
        }
        val changed = pages.updated(Feed.Recent, listOf(MessageUpdate.React(6201, reaction, true)), true)
        assertEquals(listOf(reaction), changed[3100].reactions)
        assertTrue(pages[3100].reactions.isEmpty())
        assertSame(pages[3101], changed[3101])
    }

    @Test fun `bulk updates and echoes reuse unchanged pages and respect the order of arrivals`() {
        val cache = WorkspaceCache().apply { clear(registered = true) }
        val rows = listOf(row, row.copy(id = 12))
        cache.rememberLatest(Feed.Recent, Page(rows, true), cache.revision)
        cache.rememberLatest(Feed.Chat(chat), Page(rows, true), cache.revision)
        val other = Feed.Chat(chat.copy(topic = "Other"))
        cache.rememberLatest(other, Page(listOf(row.copy(id = 90, conversation = other.conversation)), true), cache.revision)
        val untouched = cache.latest(other)
        val flags = MessageUpdate.Flags(setOf(10, 11, 12), MessageUpdate.Flag.Starred, true)
        val arrival = MessageUpdate.New(row.copy(id = 11))
        val all = MessageUpdate.Flags(emptySet(), MessageUpdate.Flag.Read, true, all = true)
        cache.update(listOf(flags, arrival, all))
        val page = cache.recent!!
        assertEquals(listOf(10L, 11L, 12L), page.messages.map { it.id })
        assertEquals(listOf(true, false, true), page.messages.map { it.starred })
        assertTrue(page.messages.none { it.unread })
        assertEquals(page, cache.latest(Feed.Chat(chat)))
        assertNotSame(untouched, cache.latest(other))
        val otherPage = cache.latest(other)
        cache.update(listOf(arrival, all, flags.copy(ids = setOf(10, 12))))
        assertSame(page, cache.recent)
        cache.update(listOf(flags))
        assertSame(otherPage, cache.latest(other))
        assertTrue(cache.recent!!.messages.all { it.starred })
        assertFalse(page.messages[1].starred)
    }

    @Test fun `metadata changes share parsed content and repeated events keep the same row`() {
        val body = row.body
        var current = row
        for (flag in listOf(MessageUpdate.Flag.Read, MessageUpdate.Flag.Starred, MessageUpdate.Flag.Collapsed)) {
            val update = MessageUpdate.Flags(setOf(row.id), flag, true)
            val changed = current.apply(update)
            assertNotSame(current, changed)
            assertSame(changed, changed.apply(update))
            assertSame(body, changed.body)
            current = changed
        }
        val reaction = MessageUpdate.React(row.id, Reaction(Emoji("wave"), 2), true)
        val reacted = current.apply(reaction)
        assertSame(body, reacted.body)
        assertSame(reacted, reacted.apply(reaction))
        assertSame(body, reacted.apply(reaction.copy(add = false)).body)
        assertNotSame(body, current.apply(MessageUpdate.Flags(setOf(row.id), MessageUpdate.Flag.HidePreviews, true)).body)
        assertNotSame(body, current.copy(html = "<p>New text</p>").body)
        assertTrue(row.unread)
        assertFalse(row.starred)
    }

    @Test fun `typing during a pending read or edit keeps the rendered message until the content changes`() {
        val pending = PendingChanges()
        val state = Workspace(messages = listOf(row))
        pending.read(listOf(row.id))
        val preview = pending.display(state).messages.single()
        assertFalse(preview.unread)
        assertSame(row.body, preview.body)
        val edit = ContentChange(row, "<p>Revised</p>")
        pending.start(row, MessageChange.Edit("Heading", "Revised"), row.sender.id, null, edit)
        val edited = pending.display(state).messages.single().body
        assertEquals("Revised", edited.preview)
        repeat(10) { assertSame(edited, pending.display(state.copy(draft = "draft $it")).messages.single().body) }
        val live = row.copy(html = "<p>Another edit</p>")
        assertSame(live.body, pending.display(state.copy(messages = listOf(live))).messages.single().body)
        pending.finish(row.id)
        assertSame(row.body, pending.display(state).messages.single().body)
    }
}
