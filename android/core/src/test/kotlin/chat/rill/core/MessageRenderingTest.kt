package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class MessageRenderingTest {
    private val chat = Conversation.Thread(Channel(10, "design"), "Layout")
    private val row = Message(10, Person(1, "Alex"), chat, 1, "<p><strong>Heading</strong></p>", true)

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
