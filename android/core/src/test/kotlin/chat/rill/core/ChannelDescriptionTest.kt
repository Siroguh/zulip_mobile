package chat.rill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChannelDescriptionTest {
    private val info = ChannelInfo(Channel(10, "Design"))

    @Test fun `immediate channel matches defer HTML and merge only visible labels in directory order`() = runBlocking {
        val cold = info.copy(renderedDescription = """<p><a href="https://hidden.example">Notes</a></p>""")
        val named = ChannelInfo(Channel(12, "Notes"), renderedDescription = "<p>Not needed</p>")
        val hidden = ChannelInfo(Channel(13, "Plans"), description = "Notes", renderedDescription = """
            <div class="spoiler-block"><div class="spoiler-header">Roadmap</div><div class="spoiler-content">Notes</div></div>""")
        val plain = ChannelInfo(Channel(14, "Research"), description = "Field notes")
        val rows = listOf(cold, named, hidden, plain)
        assertSame(rows, ChannelSearch(rows, " ").rows)
        val first = ChannelSearch(rows, " notes ")
        assertTrue(first.searching)
        assertEquals(listOf(named, plain), first.rows)
        assertEquals(listOf(null, null, null, "Field notes"), rows.map { it.cachedDescription })
        val expected = listOf(cold, named, plain)
        assertEquals(expected, first.complete())
        assertNull(named.cachedDescription)
        val next = ChannelSearch(rows, "NOTES")
        assertFalse(next.searching)
        assertSame(next.rows, next.complete())
        assertEquals(expected, next.rows)
        assertTrue(ChannelSearch(rows, "hidden").complete().isEmpty())
    }

    @Test fun `large discovery sorts unjoined names and skips HTML for a name match`() = runBlocking {
        val channels = (10000L downTo 1).map { id ->
            ChannelInfo(Channel(id, (if (id % 2 == 0L) "team" else "Team") + id.toString().padStart(5, '0')),
                renderedDescription = "<p>Notes</p>")
        }
        val sorted = channels.orderedChannels(setOf(2L, 10_000L))
        assertEquals((1L..9999L).filterNot { it == 2L }, sorted.map { it.channel.id })
        val matches = ChannelSearch(sorted, "team")
        assertFalse(matches.searching)
        assertEquals(sorted, matches.complete())
        assertTrue(sorted.all { it.cachedDescription == null })
    }

    @Test fun `browse search excludes spoiler text and URL targets while keeping visible labels`() {
        val item = info.copy(description = "[Handbook](https://hidden.example) secret", renderedDescription = """
            <p><a href="https://hidden.example">Handbook</a></p>
            <div class="spoiler-block"><div class="spoiler-header">Notes</div><div class="spoiler-content">secret</div></div>
        """.trimIndent())
        assertTrue(item.matches("handbook"))
        assertTrue(item.matches("notes"))
        assertFalse(item.matches("hidden"))
        assertFalse(item.matches("secret"))
        assertTrue(item.matches("design"))
    }

    @Test fun `descriptions keep file links without loading inline images or website cards`() {
        val html = """<p><img class="inline-image" alt="Plan" data-original-src="/user_uploads/1/a.png" src="/thumb"></p>
            <div class="message_inline_image"><a href="/user_uploads/1/b.png"><img src="/thumb"></a></div>
            <div class="message_embed"><a href="https://example.org">Example</a></div>"""
        val body = info.copy(renderedDescription = html).descriptionBody()!!
        assertTrue(body.blocks.all { it is Block.Paragraph })
        assertTrue(body.previewRuns.none { it.image != null })
        assertEquals(setOf("/user_uploads/1/a.png", "/user_uploads/1/b.png", "https://example.org"), body.visibleLinks())
        assertEquals("Plan", body.previewRuns.first().text)
        assertTrue(MessageBody(html).previewRuns.any { it.image != null })
    }

    @Test fun `editing counts Unicode code points and keeps the full overlong input`() {
        val edit = ChannelPanel.Edit(info, info.copy(description = "📌"), nameLimit = 6, descriptionLimit = 1)
        assertTrue(edit.valid)
        assertFalse(edit.copy(input = edit.input.copy(channel = Channel(10, "Design📌"))).valid)
        val long = edit.copy(input = edit.input.copy(description = "📌a"))
        assertTrue(long.descriptionTooLong)
        assertFalse(long.valid)
        assertEquals("📌a", long.input.description)
    }
}
