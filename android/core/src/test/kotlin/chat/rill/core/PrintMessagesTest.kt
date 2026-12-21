package chat.rill.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class PrintMessagesTest {
    private val sam = Person(2, "Sam")
    private val hidden = Person(3, "Hidden")
    private val topic = Conversation.Thread(Channel(7, "design"), "Layout")
    private val first = Message(10, sam, topic, 123, "<p>First <b>line</b></p>", true)
    private val base = Workspace(screen = Screen.Thread(topic), messages = listOf(first), mutesLoaded = true, loading = false,
        mutedUsers = setOf(hidden.id), draft = "not sent")

    @Test fun `printing keeps loaded message order and visible text without hidden content or drafts`() = runTest {
        val safe = """<blockquote><p>Quote</p></blockquote><div class="spoiler-block"><div class="spoiler-header">Details</div>
            <div class="spoiler-content">secret</div></div><p><a href="/user_uploads/1/file">File</a></p>"""
        val state = base.copy(messages = listOf(first, first.copy(id = 11, sender = hidden), first.copy(id = 12, collapsed = true),
            first.copy(id = 13, html = safe), first.copy(id = 14, conversation = topic.copy(topic = "Other")), first.copy(id = -1)))
        val rows = (state.printSelection("general", "muted") as PrintSelection.Ready).messages
        assertEquals(listOf("First line", "> Quote\nDetails\nFile"), rows.map { it.text })
        assertEquals("#design › Layout", rows.first().destination)
        assertEquals("Sam", rows.first().sender)
        assertEquals(123L, rows.first().timestamp)
    }

    @Test fun `printing respects feed visibility and search scope and masks muted group participant names`() = runTest {
        val group = Conversation.Direct.of(listOf(sam, hidden), Person(1, "Me"))
        val state = base.copy(screen = Screen.Timeline(), messages = listOf(first, first.copy(id = 11, conversation = group)),
            topicSettings = TopicSettings().apply(listOf(topic.setting(TopicVisibility.Muted))))
        val feed = state.printSelection("general", "muted") as PrintSelection.Ready
        assertEquals("Sam, muted", feed.messages.single().destination)
        val search = state.copy(screen = Screen.Results(Search("line")))
        assertEquals(2, (search.printSelection("general", "muted") as PrintSelection.Ready).messages.size)
        assertSame(PrintSelection.Empty, search.copy(screen = Screen.Results(Search("is:unread"), true)).printSelection("", ""))
    }

    @Test fun `printing declines unavailable or oversized selections instead of silently truncating`() = runTest {
        for (state in listOf(base.copy(mutesLoaded = false), base.copy(loading = true), base.copy(problem = Problem.Forbidden),
            base.copy(messages = emptyList()), base.copy(changing = 10))) assertSame(PrintSelection.Empty, state.printSelection("", ""))
        val many = List(30) { first.copy(id = it + 1L, html = "a".repeat(10_000)) }
        assertSame(PrintSelection.TooLarge, base.copy(messages = many).printSelection("", ""))
    }
}
