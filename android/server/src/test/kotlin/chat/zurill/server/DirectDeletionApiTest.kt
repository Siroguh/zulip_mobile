package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class DirectDeletionApiTest {
    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readText()
    private val group = json.parseToJsonElement(fixture("messages.json")).jsonObject.getValue("messages").jsonArray
        .single { it.jsonObject.getValue("id").jsonPrimitive.long == 105L }.jsonObject
    private fun MockWebServer.reply(data: String) = enqueue(MockResponse.Builder().body(data).build())
    private fun withClient(test: suspend MockWebServer.(ChatClient) -> Unit) = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("profile.json"))
            val account = Account.create("office.example.org", "alex@example.org", "test-key")
            val client = Zulip().connect(account, server.url("/").toString().dropLast(1))
            server.takeRequest()
            server.test(client)
        }
    }

    @Test fun `pages and rate limit rechecks target exactly the group and delete carries only its message ID`() = withClient { client ->
        val chat = Conversation.Direct.of(listOf(Person(5, "Sam"), Person(4, "Lee")), client.me)
        for ((position, anchor, count) in listOf(Triple(Position.Latest, "newest", 75), Triple(Position.Before(110), "110", 75),
            Triple(Position.Around(105), "105", 0))) {
            reply("""{"result":"success","messages":[$group],"found_newest":true,"found_oldest":true,"history_limited":false}""")
            val page = client.directDeletionPage(chat, position, if (position is Position.Around) 1 else 75)
            assertEquals(chat.key, page.messages.single().conversation.key)
            val read = takeRequest()
            assertEquals("GET", read.method)
            assertEquals("/api/v1/messages", read.url.encodedPath)
            assertEquals(mapOf("anchor" to anchor, "num_before" to count.toString(), "num_after" to "0",
                "include_anchor" to (position !is Position.Before).toString(), "apply_markdown" to "true",
                "allow_empty_topic_name" to "true", "narrow" to """[{"operator":"dm","operand":[4,5]}]"""),
                read.url.queryParameterNames.associateWith { read.url.queryParameter(it) })
        }
        reply("""{"result":"success","message":$group}""")
        assertEquals(chat.key, client.messageConversation(105).key)
        assertEquals("/api/v1/messages/105", takeRequest().url.encodedPath)
        reply("""{"result":"success","msg":""}""")
        client.change(105, MessageChange.Delete)
        val delete = takeRequest()
        assertEquals("DELETE", delete.method)
        assertEquals("/api/v1/messages/105", delete.url.encodedPath)
        assertNull(delete.url.query)
        assertTrue(delete.body?.utf8().isNullOrEmpty())
    }

    @Test fun `ambiguous recipient data or a different signed in actor fails closed`() = withClient { client ->
        val chat = Conversation.Direct.of(listOf(Person(4, "Lee"), Person(5, "Sam")), client.me)
        val people = group.getValue("display_recipient").jsonArray
        for (invalid in listOf(people.drop(1), people + people[0])) {
            val row = JsonObject(group + ("display_recipient" to JsonArray(invalid)))
            reply("""{"result":"success","messages":[$row],"found_newest":true,"found_oldest":true,"history_limited":false}""")
            assertTrue(runCatching { client.directDeletionPage(chat, Position.Latest, 75) }.exceptionOrNull() is ChatFailure)
        }
        reply(fixture("profile.json").replace("\"user_id\":1", "\"user_id\":2"))
        assertEquals(Problem.Credentials, (runCatching { client.currentRole() }.exceptionOrNull() as ChatFailure).problem)
    }

    @Test fun `only deletion requires explicit success and complete paging metadata even at an empty boundary`() = withClient { client ->
        val chat = Conversation.Direct.of(listOf(Person(4, "Lee"), Person(5, "Sam")), client.me)
        val sparse = """{"messages":[$group],"found_oldest":true}"""
        reply(sparse)
        assertEquals(chat.key, client.messages(Feed.Chat(chat)).messages.single().conversation.key)
        val empty = """{"result":"success","messages":[],"found_oldest":true,"found_newest":false,"history_limited":false}"""
        for (invalid in listOf(sparse, empty.replace("\"result\":\"success\",", ""), empty.replace("success", "error"),
            empty.replace(",\"history_limited\":false", ""), empty.replace("\"found_newest\":false,", ""),
            empty.replace("\"messages\"", "\"ignored_parameters_unsupported\":[\"narrow\"],\"messages\""))) {
            reply(invalid)
            val failure = runCatching { client.directDeletionPage(chat, Position.Before(105), 75) }.exceptionOrNull()
            assertEquals(Problem.Server, (failure as ChatFailure).problem)
        }
        reply(empty)
        assertTrue(client.directDeletionPage(chat, Position.Before(105), 75).oldest)
    }

    @Test fun `only explicit success confirms a delete and the transport never replays a rejection`() = withClient { client ->
        suspend fun failure() = runCatching { client.change(105, MessageChange.Delete) }.exceptionOrNull() as ChatFailure
        reply("{}")
        assertEquals(Problem.Server, failure().problem)
        reply("""{"result":"error"}""")
        assertEquals(Problem.Server, failure().problem)
        val rateLimit = fixture("rate-limit.json")
        enqueue(MockResponse.Builder().code(429).body(rateLimit).build())
        val limited = failure()
        assertEquals(Problem.RateLimit, limited.problem)
        assertEquals(2_124L, limited.retryInMillis)
        enqueue(MockResponse.Builder().code(429).addHeader("Retry-After", "7").build())
        assertEquals(7_000L, failure().retryInMillis)
        enqueue(MockResponse.Builder().code(429).body(" ".repeat(8192) + rateLimit).build())
        assertNull(failure().retryInMillis)
        enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
        assertEquals(Problem.Server, failure().problem)
        assertEquals(7, requestCount)
    }

    @Test fun `demo owner can remove both sides of a group without touching other DMs or a later arrival`() = runBlocking {
        val demo = DemoClient(::fixture)
        assertEquals(UserRole.Owner, demo.currentRole())
        val rules = demo.changes().first().filterIsInstance<Change.MessageRules>().single().policy
        val chat = demo.messageConversation(105) as Conversation.Direct
        val feed = Feed.Chat(chat)
        val sent = demo.send(chat, "Reply")
        assertEquals(sent, demo.directDeletionPage(chat, Position.Latest, 1).messages.single().id)
        val earlier = demo.directDeletionPage(chat, Position.Before(sent), 1)
        assertTrue(earlier.oldest)
        val received = earlier.messages.single()
        assertEquals(105L, received.id)
        assertEquals(DeleteAccess.Any, demo.deleteAccess(received, rules))
        val arrival = demo.send(chat, "New")
        demo.change(sent, MessageChange.Delete)
        demo.change(received.id, MessageChange.Delete)
        assertEquals(arrival, demo.messages(feed).messages.single().id)
        assertEquals("dm:3", demo.messageConversation(112).key)
    }
}
