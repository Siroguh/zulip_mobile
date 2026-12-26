package chat.zurill.core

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
        assertTrue((rows.first().blocks.single() as Block.Paragraph).spans.last().bold)
        assertFalse(rows.last().blocks.toString().contains("secret"))
        assertNull((rows.last().blocks.last() as Block.Paragraph).spans.single().href)
    }

    @Test fun `offline and print grids preserve alignment while dropping links and spoiler tables`() = runTest {
        val source = "A | B | C\n:--- | :---: | ---:\n[label](https://example.org/private) | **OK** | 7\n\n" +
            "```spoiler Details\nX | Y\n---: | :---\nsecret | 42\n```"
        val message = first.copy(html = localMarkdown(source))
        val state = base.copy(messages = listOf(message))
        val printed = (state.printSelection("", "") as PrintSelection.Ready).messages.single()
        assertEquals("A | B | C\nlabel | OK | 7\nDetails", printed.text)
        assertEquals(message.offlineBlocks(), printed.blocks)
        val table = printed.blocks.filterIsInstance<Block.Table>().single()
        assertEquals(listOf(TableAlignment.Left, TableAlignment.Center, TableAlignment.Right), table.alignments)
        assertNull(table.rows.last().first().spans.single().href)
        assertTrue(table.rows.last()[1].spans.single().bold)
        assertFalse(printed.blocks.toString().contains("secret"))
        assertTrue(listOf(table).presentationCost() > listOf(table.copy(alignments = emptyList())).presentationCost())
    }

    @Test fun `print image slots only reference exact visible upload previews and never expose paths to the document`() = runTest {
        fun image(name: String) = """<div class="message_inline_image"><a href="/user_uploads/1/a/$name.png"><img src="/user_uploads/thumbnail/1/a/$name.png/840x560.webp"></a></div>"""
        val hiddenImage = """<div class="spoiler-block"><div class="spoiler-content">${image("hidden")}</div></div>"""
        val forged = image("other").replace("src=\"/", "src=\"https://elsewhere.example.org/")
        val state = base.copy(messages = listOf(first.copy(html = image("one") + hiddenImage + forged),
            first.copy(id = 11, html = image("muted"), sender = hidden), first.copy(id = 12, collapsed = true, html = image("collapsed")),
            first.copy(id = 13, html = image("one") + image("two"))))
        suspend fun ready(value: Workspace) = value.printSelection("", "", "demo.example.org") as PrintSelection.Ready
        val print = ready(state)
        assertEquals(listOf("one.png", "two.png"), print.thumbnails.map { it.file.name })
        assertEquals(listOf(listOf(0), listOf(0, 1)), print.messages.map { it.images })
        assertTrue(print.messages.none { "/user_uploads" in it.blocks.toString() })
        assertTrue(ready(state.copy(previews = Change.Previews(false))).thumbnails.isEmpty())
        val many = ready(base.copy(messages = List(12) { first.copy(id = it + 1L, html = image("pic$it")) }))
        assertTrue(many.limited)
        assertEquals(8, many.thumbnails.size)
        assertTrue(many.messages.last().images.isEmpty())
        assertEquals("pic11.png", many.messages.last().text)
    }

    @Test fun `printed poll counts and completed tasks contain no voter records or fallback HTML`() = runTest {
        val widget = MessageWidget(WidgetKind.Poll, "Lunch", listOf(WidgetItem("private-key", "Soup", voters = setOf(42L, 63L))))
        val tasks = MessageWidget(WidgetKind.Tasks, "Prepare", listOf(WidgetItem("2", "Order", "today", completed = true)))
        val state = base.copy(messages = listOf(first.copy(widget = widget), first.copy(id = 11, widget = tasks)))
        val print = state.printSelection("", "") as PrintSelection.Ready
        assertEquals(listOf("Lunch\n2 · Soup", "Prepare\n☑ Order — today"), print.messages.map { it.text })
        assertTrue((print.messages.last().blocks.last() as Block.Paragraph).spans.last().strike)
        assertFalse(print.messages.first().blocks.toString().contains("private-key"))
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
