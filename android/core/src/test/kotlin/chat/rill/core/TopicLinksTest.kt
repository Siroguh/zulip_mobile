package chat.rill.core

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
