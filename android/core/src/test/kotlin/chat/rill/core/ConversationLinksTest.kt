package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class ConversationLinksTest {
    private val origin = "https://chat.example.org:8443"
    private val me = Person(3, "Alex")
    private fun parse(text: String) = conversationLink(text, origin)

    @Test fun `web slugs, escaped topics, general chat, moved topics and message anchors stay distinct`() {
        val topic = Conversation.Thread(Channel(42, "design"), "V2.0 / café 🚀")
        val url = "$origin/${topic.fragment(me)}"
        assertEquals("$origin/#narrow/channel/42-design/topic/V2.2E0.20.2F.20caf.C3.A9.20.F0.9F.9A.80", url)
        assertEquals(ConversationLink.ChannelLink(42, topic.topic), parse(url))
        assertEquals(ConversationLink.ChannelLink(42, ""), parse("/#narrow/stream/42-design/topic/"))
        assertEquals(ConversationLink.ChannelLink(42, null), parse("#narrow/channel/42-design"))
        assertEquals(ConversationLink.ChannelLink(42, null), parse("#topics/channel/42-design"))
        assertEquals(ConversationLink.ChannelLink(42, "A B"), parse("#narrow/channel/42-design/topic/A%20B"))
        assertEquals(ConversationLink.Anchored(91, false, null), parse(topic.fragment(me, 91)))
        assertEquals(ConversationLink.Anchored(91, true, null), parse("$url/near/91"))
    }

    @Test fun `all DM participants copy the same link including themselves`() {
        val other = Person(2, "Sam")
        val group = listOf(me, Person(1, "Lee"), other)
        for (person in group) assertEquals("#narrow/dm/1,2,3-group", Conversation.Direct.of(group, person).fragment(person))
        assertEquals("#narrow/dm/2,3-dm", Conversation.Direct.of(listOf(other), me).fragment(me))
        assertEquals("#narrow/dm/3-dm", Conversation.Direct.of(listOf(me), me).fragment(me))
        assertEquals(ConversationLink.Anchored(11, true, ConversationLink.Direct(setOf(2, 3))), parse("#narrow/pm-with/2,3-dm/near/11"))
    }

    @Test fun `other servers, malformed operands and additional filters never silently open as conversations`() {
        for (prefix in listOf("https://chat.example.org/", "http://chat.example.org:8443/", "//elsewhere.example.org/",
            "https://user@chat.example.org:8443/", "/other/", "/?q=test")) assertNull(parse("${prefix}#narrow/channel/42"))
        for (path in listOf("channel/42/topic/.FF", "channel/42/topic/.00", "channel/42/topic/test/near/-1",
            "channel/42/topic/test/is/starred", "dm/1,,2", "dm/0", "channel/42/sender/1", "channel/42/topic/a/near/3/is/unread")) {
            assertNull(path, parse("#narrow/$path"))
        }
    }
}
