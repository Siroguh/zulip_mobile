package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class SearchMatchesTest {
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()

    @Test fun `check only requested messages with the original scope and exclusions`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            fun reply(text: String) = server.enqueue(MockResponse.Builder().body(text).build())
            reply(fixture("profile"))
            val account = Account.create("office.example.org", "alex@example.org", "test-key")
            val client = Zulip().connect(account, server.url("/").toString().dropLast(1))
            server.takeRequest()
            val feed = Feed.Results(Search("channel:20 -is:starred sketch"))
            reply(fixture("message-matches"))
            val found = requireNotNull(client.searchMatches(feed, setOf(113L, 111L)))
            val request = server.takeRequest()
            assertEquals("/api/v1/messages/matches_narrow", request.url.encodedPath)
            assertEquals("[111,113]", request.url.queryParameter("msg_ids"))
            assertEquals("""[{"operator":"channel","operand":20},{"operator":"is","operand":"starred","negated":true},{"operator":"search","operand":"sketch"}]""",
                request.url.queryParameter("narrow"))
            assertEquals(setOf(111L), found.keys)
            assertEquals("Inbox layout", found[111L]?.subject)
            assertTrue(found[111L]?.content?.contains("class=\"highlight\"") == true)
            reply(fixture("message-matches"))
            assertEquals(Problem.Server, (runCatching { client.searchMatches(feed, setOf(113L)) }.exceptionOrNull() as ChatFailure).problem)
        }
    }

    @Test fun `demo checks the same search terms as the complete results page`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val feed = Feed.Results(Search("channel:20 mockups"))
        val messages = client.messages(feed).messages
        assertTrue(messages.isNotEmpty())
        val ids = messages.mapTo(mutableSetOf()) { it.id } + 9999L
        assertEquals(messages.associate { it.id to it.match }, client.searchMatches(feed, ids))
    }
}
