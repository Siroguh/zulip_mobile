package chat.zurill.android.workspace

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class NearbyDiagramsTest {
    private val author = Person(3, "River")
    private val channel = Channel(7, "Lab")
    private val thread = Conversation.Thread(channel, "Samples")
    private val workspace = Workspace(screen = Screen.Thread(thread), loading = false, mutesLoaded = true,
        subscriptions = mapOf(channel.id to Subscription(channel)))
    private fun chart(id: Int) = "xychart-beta\n title \"Test $id\"\n x-axis [A,B,C,D,E,F,G,H,I,J]\n" +
        " y-axis \"Count\" 0 --> 20\n bar [1,2,3,4,5,6,7,8,9,10]\n line [10,9,8,7,6,5,4,3,2,1]"
    private fun code(source: String) = """<div class="codehilite" data-code-language="mermaid"><pre><code>${source.replace(">", "&gt;")}</code></pre></div>"""
    private fun row(id: Int, html: String = code(chart(id))) = Message(id.toLong(), author, thread, 1, html, unread = true)
    private fun Workspace.near(candidate: Message): List<String> {
        val visible = row(1, "<p>Text</p>").copy(conversation = (screen as? Screen.Thread)?.chat ?: thread)
        return copy(messages = listOf(visible, candidate)).nearbyDiagrams(listOf(1L), emptyList(), olderFirst = true)
    }

    @Test fun `only short simple charts and small graphs qualify`() {
        assertTrue(smallDiagram(chart(1)))
        val init = """%%{init: {"xyChart":{"width":720,"height":390},"themeVariables":{"xyChart":{"plotColorPalette":"#349abc"}}}}%%"""
        assertTrue(smallDiagram("$init\n${chart(1)}"))
        assertFalse(smallDiagram("$init\n$init\n${chart(1)}"))
        assertFalse(smallDiagram("$init\ngraph TD; A-->B"))
        assertTrue(smallDiagram("xychart horizontal\nline [-1.25, 0, 3.5]"))
        assertTrue(smallDiagram("graph TD; A-->B; B-->C"))
        assertTrue(smallDiagram("flowchart LR\n A[Request] --> B{Ready?}\n B -->|Yes| C[Done]"))
        val sixteen = List(16) { "1" }.joinToString(",")
        assertTrue(smallDiagram("xychart\nbar [$sixteen]"))
        for (invalid in listOf("", "xychart", "sequenceDiagram\nA->>B: Ping", "xychart\nbar [$sixteen,2]",
                "xychart\nx-axis [$sixteen,2]\nline [1]", "xychart\nline [1e99]", chart(1) + "\nbar [1]",
                "xychart\nline [1]\n" + "title x\n".repeat(9), "xychart\nline [1]\ntitle " + "x".repeat(155),
                chart(1).padEnd(513), "graph TD;" + "A-->B;".repeat(9), "graph LR;A-->B-->C",
                "graph TD; A & B --> C & D", "graph TD; A@{img: 'https://example.org/a.png'} --> B")) {
            assertFalse(smallDiagram(invalid))
        }
    }

    @Test fun `only current writable unmuted threads with known visibility can prepare`() {
        val muted = thread.setting(TopicVisibility.Muted)
        val mutedChannel = workspace.copy(subscriptions = mapOf(channel.id to Subscription(channel, ChannelOptions(muted = true))))
        val candidate = row(2)
        assertEquals(listOf(chart(2)), workspace.near(candidate))
        for (state in listOf(workspace.copy(screen = Screen.Results(Search("test"))), workspace.copy(screen = Screen.Timeline()),
                workspace.copy(loading = true), workspace.copy(posting = PostingIssue.ReadOnly), workspace.copy(mutesLoaded = false),
                workspace.copy(subscriptions = emptyMap()), workspace.copy(topicSettings = TopicSettings(mapOf(thread.key to muted))),
                mutedChannel, workspace.copy(mutedUsers = setOf(author.id)), workspace.copy(previews = Change.Previews(images = false)))) {
            assertTrue(state.near(candidate).isEmpty())
        }
        val followed = thread.setting(TopicVisibility.Followed)
        assertEquals(listOf(chart(2)), mutedChannel.copy(topicSettings = TopicSettings(mapOf(thread.key to followed))).near(candidate))
        val direct = Conversation.Direct.of(listOf(author, Person(4, "Robin")), Person(1, "Me"))
        val dm = workspace.copy(screen = Screen.Thread(direct))
        assertEquals(listOf(chart(2)), dm.near(candidate.copy(conversation = direct)))
        assertTrue(dm.copy(mutedUsers = setOf(4L)).near(candidate.copy(conversation = direct)).isEmpty())
    }

    @Test fun `hidden collapsed matched deferred and unrelated content is never prepared`() {
        val message = row(2)
        val html = message.html
        val spoiler = """<div class="spoiler-block"><div class="spoiler-content">$html</div></div>"""
        for (excluded in listOf(message.copy(collapsed = true), message.copy(previewsHidden = true),
                message.copy(widget = MessageWidget(WidgetKind.Poll, "Question")), message.copy(match = SearchMatch(html, null)),
                message.copy(conversation = thread.copy(topic = "Elsewhere")), row(2, spoiler), row(2, "<div hidden>$html</div>"),
                row(2, html.replace("<div ", "<div data-zurill-defer ")), row(2, html.replace("mermaid", "text")),
                row(2, html.replace("Test", "<span class='highlight'>Test</span>")), row(2, html.padEnd(4097)),
                row(2, "<p><a href='/user_uploads/1/a/mermaid.png'>Image</a></p>"))) {
            assertTrue(workspace.near(excluded).isEmpty())
        }
        assertEquals(listOf(chart(2)), workspace.near(row(2, spoiler + html)))
        assertTrue(workspace.copy(updating = setOf(2L)).near(message).isEmpty())
        assertTrue(message.unread)
    }

    @Test fun `sparse message keys locate both neighbors and stop at two rows per side`() {
        val chat = workspace.copy(messages = listOf(row(3), row(12), row(18, "<p>Note</p>"), row(21), row(49), row(67), row(91)))
        val visible = listOf(49L, 21L)
        assertEquals(listOf(chart(12), chart(67), chart(91)), chat.nearbyDiagrams(visible, emptyList(), olderFirst = true))
        assertEquals(listOf(chart(67), chart(12), chart(91)), chat.nearbyDiagrams(visible, emptyList(), olderFirst = false))
        for (stale in listOf(emptyList(), listOf(42L), listOf(21L, 67L), listOf(21L, 42L, 67L))) {
            assertTrue(chat.nearbyDiagrams(stale, emptyList(), true).isEmpty())
        }
        val gap = chat.copy(messages = chat.messages.map { if (it.id == 12L) it.copy(collapsed = true) else it })
        assertEquals(listOf(chart(67), chart(91)), gap.nearbyDiagrams(visible, emptyList(), true))
    }

    @Test fun `a swipe can reveal two charts in either direction with the nearest pair first`() {
        val chat = workspace.copy(messages = (1..12).map { row(it) })
        val visible = listOf(7L, 6L)
        assertEquals(listOf(5, 8, 4, 9).map(::chart), chat.nearbyDiagrams(visible, emptyList(), true))
        assertEquals(listOf(8, 5, 9, 4).map(::chart), chat.nearbyDiagrams(visible, emptyList(), false))
        assertEquals(listOf(chart(10), chart(9)), chat.nearbyDiagrams(listOf(12L, 11L), emptyList(), false))
        assertEquals(listOf(chart(3), chart(4)), chat.nearbyDiagrams(listOf(2L, 1L), emptyList(), true))
    }

    @Test fun `clipped headers share the four drawing limit and respect visibility and the hide toggle`() {
        val chat = workspace.copy(messages = (1..8).map { row(it, "<p>Caption</p>" + code(chart(it))) })
        val visible = listOf(5L, 4L)
        val fifth = chat.messages[4].body.blocks.last() as Block.Code
        fun nearby(clipped: List<Long>, vararg placed: TranscriptDiagram) =
            chat.nearbyDiagrams(visible, placed.toList(), olderFirst = true, clipped = clipped)
        assertEquals(listOf(5, 4, 3, 6).map(::chart), nearby(visible))
        assertEquals(listOf(5, 3, 6, 2).map(::chart), nearby(listOf(5L)))
        val neighbors = listOf(3, 6, 2, 7).map(::chart)
        assertEquals(neighbors, nearby(listOf(5L), TranscriptDiagram(fifth, false)))
        assertEquals(neighbors, nearby(listOf(5L), TranscriptDiagram(fifth, true)))
        assertEquals(neighbors, nearby(listOf(8L)))
        val collapsed = chat.copy(messages = chat.messages.map { if (it.id == 5L) it.copy(collapsed = true) else it })
        assertEquals(neighbors, collapsed.nearbyDiagrams(visible, emptyList(), true, listOf(5L)))
    }

    @Test fun `inner neighbors reserve space for the nearest message on each side`() {
        val middle = row(3, listOf(8, 9, 10).joinToString("") { code(chart(it)) })
        val chat = workspace.copy(messages = listOf(row(1), row(2), middle, row(4), row(5)))
        val placed = listOf(TranscriptDiagram(middle.body.blocks[1] as Block.Code, true))
        assertEquals(listOf(8, 10, 2, 4).map(::chart), chat.nearbyDiagrams(listOf(3L), placed, true, listOf(3L)))
    }

    @Test fun `inner scrolling anchors by identity and skips hidden drawings and duplicates`() {
        val middle = row(2, listOf(8, 4, 5, 6, 4, 7, 9).joinToString("") { code(chart(it)) })
        val chat = workspace.copy(messages = listOf(row(1), middle, row(3)))
        val codes = middle.body.blocks.filterIsInstance<Block.Code>()
        fun nearby(vararg placed: TranscriptDiagram) = chat.nearbyDiagrams(listOf(2L), placed.toList(), true)
        assertEquals(listOf(chart(1), chart(3)), nearby())
        val anchor = TranscriptDiagram(codes[4], true)
        assertEquals(listOf(chart(6), chart(7), chart(1), chart(3)), nearby(anchor))
        assertEquals(listOf(chart(6), chart(1), chart(3)), nearby(anchor, TranscriptDiagram(codes[5], false)))
        assertEquals(listOf(chart(6), chart(9), chart(1), chart(3)), nearby(anchor, TranscriptDiagram(codes[5], true)))
        assertEquals(listOf(chart(4), chart(1), chart(3)), nearby(TranscriptDiagram(codes[2], true), TranscriptDiagram(codes[3], true)))
    }
}
