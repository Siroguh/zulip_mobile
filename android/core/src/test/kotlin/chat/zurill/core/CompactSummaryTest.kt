package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class CompactSummaryTest {
    private val chat = Conversation.Thread(Channel(20, "Design"), "Layout")
    private val sender = Person(2, "Alex")

    @Test fun `compact structure and styles leave the search excerpt and original uploads intact`() {
        val html = """<h2>Review</h2><blockquote><p><em>Today</em></p></blockquote><hr>
            <ol start="3"><li><a href="user_uploads/1/a/clip.mp4"><strong>Demo</strong></a></li></ol>
            <table><tr><th>Audio</th><th>Status</th></tr><tr><td><audio title="Track" src="/user_uploads/1/b/audio.ogg"></audio></td>
            <td><del>Pending</del></td></tr></table>
            <div class="spoiler-block"><div class="spoiler-header">Details</div>
            <div class="spoiler-content"><p><a href="/user_uploads/1/c/private.mp4">Secret</a></p></div></div>"""
        val message = Message(10, sender, chat, 1, html, true)
        val runs = message.body.compactRuns.forSummaryLines(2)
        assertEquals("Review │ Today ——— 3. Demo Audio │ Status Track │ Pending Details", runs.joinToString("") { it.text })
        assertEquals(listOf("Review", "Demo", "Audio", "Status"), runs.filter { it.bold }.map { it.text })
        assertTrue(runs.single { it.text == "Today" }.italic)
        assertTrue(runs.single { it.text == "Pending" }.strike)
        assertEquals(2, runs.count { it.href != null })
        assertEquals("Review Today Demo Audio Status Track Pending Details", message.preview)
        val match = requireNotNull(LocalMatch.find(message, "demo", message.preview))
        assertEquals(match.excerpt, match.runs.joinToString("") { it.text })
        assertEquals("Demo", match.excerpt.substring(match.range))
        val files = message.body.uploads("example.org").toList()
        assertEquals(listOf("clip.mp4", "audio.ogg"), files.map { it.name })
        assertTrue(files.first().isVideo && files.last().isAudio)
    }

    @Test fun `shortening a draft keeps Unicode pairs whole and leaves later files for the full review`() {
        val title = "a".repeat(159)
        val source = "**${title}🚀** [Later](/user_uploads/1/a/later.webm)"
        val body = MessageBody(localMarkdown(source, imagePreviews = false))
        val short = body.compactRuns.forSummaryLines(1)
        assertEquals(listOf(Run(title, bold = true), Run("…")), short)
        assertSame(body.compactRuns, body.compactRuns.forSummaryLines(2))
        assertEquals("${title}🚀 Later", body.preview)
        assertTrue(body.uploads("example.org").single().isVideo)
    }

    @Test fun `lookup and quote selection keep muted and collapsed uploads out of review`() {
        val clip = Message(10, sender, chat, 1, "<p><a href='/user_uploads/1/a/clip.mp4'>Demo</a></p>", true)
        val page = LookupPage(Feed.Recent, messages = listOf(clip))
        val state = Workspace(screen = Screen.Thread(chat), messages = page.messages, mutesLoaded = true)
        assertSame(clip, page.visible(state).single())
        assertSame(clip, state.quotable().single())
        assertTrue(state.canPreviewLinkedMedia(clip))
        assertFalse(state.canPreviewLinkedMedia(clip.copy(previewsHidden = true)))
        assertTrue(page.visible(state.copy(mutesLoaded = false)).isEmpty())
        val muted = state.copy(mutedUsers = setOf(sender.id))
        assertTrue(muted.quotable().isEmpty())
        assertFalse(muted.canPreviewLinkedMedia(page.visible(muted).single()))
        val collapsed = clip.copy(collapsed = true)
        assertTrue(state.copy(messages = listOf(collapsed)).quotable().isEmpty())
        assertFalse(state.canPreviewLinkedMedia(collapsed))
    }
}
