package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

class AlertActionTest {
    private val account = Account.create("office.example.org", "alex@example.org", "test-key")
    private val id = WorkspaceId(account.origin, 1)
    private val topic = AlertTarget(111, null, true, AlertTarget.topic(20, "Inbox layout"))
    private val direct = AlertTarget(112, setOf(1, 3))
    private val reply = AlertCommand.Reply("  Thanks! 🎉")
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private val access = fixture("alert-action-queue")
    private val messages = json.parseToJsonElement(fixture("messages")).jsonObject.getValue("messages").jsonArray
    private fun page(target: AlertTarget): String {
        val row = messages.single { it.jsonObject.number("id") == target.message }.toString().replace("[\"read\"]", "[]")
        return """{"result":"success","messages":[$row]}"""
    }
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.api() = Api(OkHttpClient.Builder().callTimeout(3, TimeUnit.SECONDS).build(),
        url("/").toString().dropLast(1), account)
    private suspend fun MockWebServer.prepare(target: AlertTarget, queue: String = access, message: String = page(target)): AlertActionStore {
        reply(fixture("profile")); reply(queue); reply("{}"); reply(message)
        return api().alertActions(id.userId)
    }
    private fun MockWebServer.request(path: String): String {
        val request = takeRequest()
        assertEquals("/api/v1/$path", request.url.encodedPath)
        return URLDecoder.decode(request.body!!.utf8(), "UTF-8")
    }

    @Test fun `reply to an existing topic checks recursive post grant and rechecks the anchor before one send`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = server.prepare(topic)
            server.reply(fixture("user-groups")); server.reply(page(topic)); server.reply(fixture("message-sent"))
            var claims = 0
            store.run(id, topic, reply) { claims++; assertEquals(6, server.requestCount) }
            assertEquals(1, claims); assertEquals(7, server.requestCount)
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            val registration = server.request("register")
            assertTrue("subscription" in registration)
            assertTrue("""client_capabilities={"empty_topic_name":true,"notification_settings_null":true}""" in registration.split('&'))
            assertEquals("DELETE", server.takeRequest().method)
            val lookup = server.takeRequest().url
            assertEquals("[111]", lookup.queryParameter("message_ids"))
            assertTrue("unread" in lookup.queryParameter("narrow").orEmpty())
            assertEquals("/api/v1/user_groups", server.takeRequest().url.encodedPath)
            assertEquals(lookup, server.takeRequest().url)
            val send = server.takeRequest()
            assertEquals("POST", send.method); assertEquals("/api/v1/messages", send.url.encodedPath)
            assertNotNull(send.headers["Idempotency-Key"])
            assertEquals("type=channel&to=20&topic=Inbox layout&content=  Thanks! 🎉&read_by_sender=true",
                URLDecoder.decode(send.body!!.utf8(), "UTF-8"))
        }
    }

    @Test fun `general chat keeps an empty topic and blank replies or mismatched origins stop before registration`() = runBlocking {
        val general = AlertTarget(102, null, true, AlertTarget.topic(60, ""))
        MockWebServer().use { server ->
            server.start()
            val store = server.prepare(general)
            val other = id.copy(origin = "https://other.example.org")
            assertTrue(runCatching { store.run(other, general, reply) { fail() } }.exceptionOrNull() is ChatFailure)
            assertTrue(runCatching { store.run(id, general, AlertCommand.Reply(" \n")) { fail() } }.exceptionOrNull() is ChatFailure)
            assertEquals(1, server.requestCount)
            server.reply(page(general)); server.reply(fixture("message-sent"))
            store.run(id, general, reply) {}
            assertEquals(6, server.requestCount)
            repeat(5) { server.takeRequest() }
            assertTrue(server.request("messages").startsWith("type=channel&to=60&topic=&content="))
        }
    }

    @Test fun `a group reply keeps every other participant and a lost acknowledgement is never replayed`() = runBlocking {
        val group = AlertTarget(105, setOf(1, 4, 5))
        MockWebServer().use { server ->
            server.start()
            val store = server.prepare(group)
            server.reply(fixture("members")); server.reply(page(group)); server.reply("{}")
            assertTrue(runCatching { store.run(id, group, reply) {} }.exceptionOrNull() is ChatFailure)
            assertEquals(7, server.requestCount)
            repeat(6) { server.takeRequest() }
            assertTrue(server.request("messages").startsWith("type=direct&to=[4,5]&content="))
        }
    }

    @Test fun `wrong user moved deleted read collapsed muted or incomplete targets cannot reach a write`() = runBlocking {
        MockWebServer().use { server ->
            server.start(); server.reply(fixture("profile"))
            assertTrue(runCatching { server.api().alertActions(2) }.exceptionOrNull() is ChatFailure)
            assertEquals(1, server.requestCount)
            for ((target, message) in listOf(
                topic to page(topic).replace("Inbox layout", "Elsewhere"),
                topic to page(topic).replace("\"stream_id\":20", "\"stream_id\":10"),
                topic to page(topic).replace("subject", "missing"),
                topic to """{"result":"success","messages":[]}""",
                direct to page(direct).replace("\"id\":1,", "\"id\":4,"),
                direct to page(direct).replace("\"flags\":[]", "\"flags\":[\"read\"]"),
                direct to page(direct).replace("\"flags\":[]", "\"flags\":[\"collapsed\"]"),
                direct to page(direct).replace("flags", "missing"),
            )) {
                val before = server.requestCount
                val store = server.prepare(target, message = message)
                assertTrue(runCatching { store.run(id, target, AlertCommand.Read) { fail() } }.exceptionOrNull() is ChatFailure)
                assertEquals(before + 4, server.requestCount)
            }
            val muted = server.prepare(direct, access.replace("\"muted_users\":[]", "\"muted_users\":[{\"id\":3}]"))
            assertTrue(runCatching { muted.run(id, direct, reply) { fail() } }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `missing or denied grants wildcard oversized reply late move and revoked token stop before sending`() = runBlocking {
        for (case in listOf("missing", "denied", "wildcard", "limit", "move", "revoked", "direct")) {
            MockWebServer().use { server ->
                server.start()
                val target = if (case == "direct") direct else topic
                val queue = when (case) {
                    "missing" -> access.replace("can_send_message_group", "missing")
                    "denied" -> access.replace("\"can_send_message_group\":5", "\"can_send_message_group\":8")
                    "limit" -> access.replace("10000", "2")
                    "direct" -> access.replace("\"direct_members\":[1]", "\"direct_members\":[]")
                    else -> access
                }
                val store = server.prepare(target, queue)
                if (case == "direct") { server.reply(fixture("members")); server.reply(fixture("members")) }
                if (case in listOf("denied", "move", "revoked")) server.reply(fixture("user-groups"))
                if (case == "move") server.reply(page(topic).replace("Inbox layout", "Other"))
                if (case == "revoked") server.reply(page(topic))
                val command = if (case == "wildcard") AlertCommand.Reply("@**all**") else reply
                var claimed = false
                val error = runCatching { store.run(id, target, command) { claimed = true; throw ChatFailure(Problem.Forbidden) } }
                assertTrue(case, error.exceptionOrNull() is ChatFailure)
                assertEquals(case, case == "revoked", claimed)
                repeat(server.requestCount) {
                    val request = server.takeRequest()
                    assertFalse(request.method == "POST" && request.url.encodedPath == "/api/v1/messages")
                }
            }
        }
    }

    @Test fun `mark read batches run backwards only in the selected topic and reauthorize each page`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = server.prepare(topic)
            server.reply(fixture("flag-batch"))
            server.reply(fixture("flag-batch").replace("109", "104").replace("111", "108").replace("false", "true"))
            var checks = 0
            store.run(id, topic, AlertCommand.Read) { checks++ }
            assertEquals(2, checks); assertEquals(6, server.requestCount)
            repeat(4) { server.takeRequest() }
            val narrow = """[{"operator":"channel","operand":20},{"operator":"topic","operand":"Inbox layout"},{"operator":"is","operand":"unread"}]"""
            for ((cursor, include) in listOf(111 to true, 109 to false)) {
                assertEquals("anchor=$cursor&include_anchor=$include&num_before=1000&num_after=0&narrow=$narrow&op=add&flag=read",
                    server.request("messages/flags/narrow"))
            }
        }
    }

    @Test fun `DM read never broadens on a stalled cursor`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val store = server.prepare(direct)
            server.reply(fixture("flag-batch").replace("111", "112")); server.reply(fixture("flag-batch"))
            assertTrue(runCatching { store.run(id, direct, AlertCommand.Read) {} }.exceptionOrNull() is ChatFailure)
            assertEquals(6, server.requestCount)
            repeat(4) { server.takeRequest() }
            repeat(2) { assertTrue("""{"operator":"dm","operand":[3]}""" in server.request("messages/flags/narrow")) }
        }
    }
}
