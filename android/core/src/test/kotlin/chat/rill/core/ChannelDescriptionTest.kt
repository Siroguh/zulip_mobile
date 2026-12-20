package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class ChannelDescriptionTest {
    private val info = ChannelInfo(Channel(10, "Design"))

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
