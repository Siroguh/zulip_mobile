package chat.zurill.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TopicLinksTest {
    private val origin = "https://chat.example.org"
    private val links = TopicLinks(origin)
    private val general = Channel(10, "general")
    private val design = Channel(20, "design", private = true)
    private val welcome = Conversation.Thread(general, "Welcome")
    private val layout = Conversation.Thread(design, "Inbox layout")
    private val me = Person(1, "Alex")
    private val maya = Person(2, "Maya")
    private val state = Workspace(mutesLoaded = true, subscriptions = listOf(general, design).associate { it.id to Subscription(it) })
    private fun link(href: String) = """<a href="$href">reference</a>"""
    private val topic = "#narrow/channel/20-design/topic/Inbox.20layout"
    private val source = Message(10, maya, welcome, 1, "<p>${link("/$topic/with/30")} ${link("$topic/near/30")}</p>", false)
    private suspend fun load(vararg messages: Message) = links.load { Page(messages.toList(), true) }

    private fun Selection.paste(value: String, level: Int = 525) = links.formatPaste(this, insert(value), state, level)?.current

    @Test fun `format a batch of pasted links at a UTF-16 caret without changing pasted code or other URLs`() = runTest {
        load(Message(30, me, layout, 2, "", false))
        val before = Selection("📌  after", 3)
        val url = "$origin/$topic"
        val code = "````\n$url\n```\n$url\n````"
        val other = "https://elsewhere.example.org/$topic"
        val pasted = "$origin/#topics/channel/10-general $url/with/30\n$code\n$other $url/near/30"
        val expected = "#**general** #**design>Inbox layout**\n$code\n$other #**design>Inbox layout@30**"
        assertEquals(before.insert(expected), before.paste(pasted))
        assertEquals(before.insert("#**design>**"), before.paste(url.substringBefore("Inbox"), 346))
        assertNull(before.paste(url.substringBefore("Inbox"), 345))
        assertNull(before.paste("$url/near/30", 318))
        assertNull(before.paste("$url/with/30", 346))
        assertNull(before.paste("$url/with/31"))
        links.apply(listOf(LinkUpdate(listOf(30), 10, "Moved")))
        assertNull(before.paste("$url/with/30"))
        assertNull(before.paste("$url/near/30"))
    }

    @Test fun `only format complete safe URLs and never reveal a private name from a numeric ID`() {
        val url = "$origin/$topic"
        val empty = Selection("", 0)
        for (invalid in listOf("$origin/#narrow/channel/20", "$origin/#narrow/stream/20-other", "$origin/#narrow/dm/1,2-dm",
            "$url.40%31", "$url.0A", "$url.2A.2A", "$url.26", "$url.3E", "$url.5B", "$url/is/unread", "$url!x/near/1",
            "[read]($url)", "[read $url here](other)", "`$url`", "<$url>", "x$url", "http://chat.example.org/$topic"))
            assertNull(invalid, empty.paste(invalid))
        assertNull(Selection("[label]( )", 9).paste(url))
        assertNull(Selection("`` ", 3).paste(url))
        assertNull(links.formatPaste(Selection("A ", 2), Selection("B $url", 2 + url.length), state, 525))
    }

    @Test fun `pasting a single web URL over selected words names the link and leaves its neighbors intact`() {
        val before = Selection("📌 Read this now", 3, 12)
        val url = "https://example.org/review?a=b&c=1#item"
        assertEquals(before.insert("[Read this]($url)"), before.paste(url))
        for (invalid in listOf("$url more", "$url\n$url", "https://x@elsewhere.org/", "https://example.org/a)b", "file:///x", "javascript:alert(1)"))
            assertNull(invalid, before.paste(invalid))
        assertNull(Selection(url, 0, url.length).paste(url))
        assertNull(Selection("`text`", 1, 5).paste(url))
        assertNull(Selection("[text](link)", 1, 5).paste(url))
    }

    @Test fun `preserve distinct message links but deduplicate topics and return the earliest linking message per topic`() = runTest {
        val later = source.copy(id = 15, html = "<p>${link("$origin$topic/with/33")} ${link("$topic/near/33")}</p>")
        load(later, source.copy(id = 20, conversation = welcome.copy(topic = "Other")))
        load(source, source.copy(id = 11, html = link(topic.lowercase())))
        val outgoing = links.connections(welcome, state).outgoing
        assertEquals(listOf(null, 30L, 33L), outgoing.map { it.message })
        assertEquals(ConversationLink.Anchored(30, false, null), outgoing.first().link)
        assertEquals(listOf(10L, 20L), links.connections(layout, state).incoming.map { it.message })
        links.apply(listOf(LinkUpdate(listOf(10), deleted = true)))
        assertEquals(listOf(11L, 20L), links.connections(layout, state).incoming.map { it.message })
    }

    @Test fun `follow loaded and remote anchor moves including empty topics and drop deleted message links`() = runTest {
        load(source)
        val moved = Conversation.Thread(general, "New")
        load(Message(30, me, moved, 2, "<p>New location</p>", false))
        assertTrue(links.connections(layout, state).empty)
        assertEquals(10L, links.connections(moved, state).incoming.single().message)
        links.load {
            links.apply(listOf(LinkUpdate(listOf(30, 31), 20, ""), LinkUpdate(listOf(30), deleted = true)))
            Page(listOf(source.copy(id = 30)), true)
        }
        val row = links.connections(welcome, state).outgoing.single()
        assertEquals(ConversationLink.ChannelLink(20, ""), row.link)
        assertEquals("", row.chat.topic)
        links.move(Move(10, welcome, moved, MoveRange.One))
        assertEquals(moved, links.connections(row.chat, state).incoming.single().chat)
        links.apply(listOf(LinkUpdate(listOf(10), edited = 10)))
        assertTrue(links.connections(row.chat, state).empty)
    }

    @Test fun `never disclose hidden sources DMs other realms or unavailable channels through either direction`() = runTest {
        val dm = Conversation.Direct.of(listOf(maya), me)
        val invalid = listOf("https://other.example.org/$topic", "#narrow/channel/20", "#narrow/dm/1,2-dm/near/2",
            "#narrow/channel/10/topic/welcome", "$topic/near/55", "$topic/is/starred").joinToString(" ") { link(it) }
        load(source.copy(html = "<p>$invalid</p><div class='spoiler-block'><div class='spoiler-content'>${source.html}</div></div>"),
            source.copy(id = 55, conversation = dm), source.copy(id = 56, collapsed = true))
        assertTrue(links.connections(welcome, state).empty)
        assertTrue(links.connections(layout, state).empty)
        load(source, Message(30, me, layout, 2, "", false))
        assertTrue(links.connections(welcome, state.copy(mutesLoaded = false)).empty)
        assertTrue(links.connections(welcome, state.copy(subscriptions = state.subscriptions - 20L)).empty)
        assertTrue(links.connections(layout, state.copy(subscriptions = state.subscriptions - 10L)).empty)
        assertTrue(links.connections(layout, state.copy(mutedUsers = setOf(2L))).empty)
        assertNull(links.connections(welcome, state.copy(mutedUsers = setOf(1L))).outgoing.single().message)
        links.clear()
        assertTrue(links.connections(welcome, state).empty)
    }
}
