package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class MessageSettingsApiTest {
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private val queue = Json.parseToJsonElement(fixture("organization-privacy-queue")).jsonObject

    @Test fun `message settings distinguish unlimited from absent or malformed time limits and reject unknown history`() {
        val settings = requireNotNull(queue.messageSettings(525))
        assertNull(settings.seconds.getValue(MessageLimit.Edit))
        assertEquals(HistoryAccess.All, settings.history)
        assertNull(queue.messageSettings(161))
        assertNull(queue.messageSettings(357))
        val old = JsonObject(queue + ("realm_allow_edit_history" to JsonPrimitive(false)))
        assertEquals(HistoryAccess.None, old.messageSettings(357)?.history)
        assertEquals(HistoryAccess.All, old.messageSettings(358)?.history)
        val name = "realm_message_content_edit_limit_seconds"
        assertNull(JsonObject(queue - name).messageSettings(525))
        for (invalid in listOf(JsonPrimitive(0), JsonPrimitive(-1), JsonPrimitive("120"), JsonPrimitive(2147483648L))) {
            assertNull(JsonObject(queue + (name to invalid)).messageSettings(525))
        }
        assertNull(JsonObject(old + ("realm_message_edit_history_visibility_policy" to JsonPrimitive("unknown"))).messageSettings(358))
    }

    @Test fun `invalid live settings do not lift deadlines or expose earlier content`() = runBlocking {
        MockWebServer().use { server ->
            fun reply(text: String) = server.enqueue(MockResponse.Builder().body(text).build())
            server.start()
            reply(fixture("profile"))
            val client = Zulip().connect(Account.create("office.example.org/", "alex@example.org", "test-key"), server.url("/").toString().dropLast(1))
            reply(fixture("message-policy-queue"))
            reply("""{"events":[{"id":6,"type":"realm","op":"update_dict","data":{
                "message_edit_history_visibility_policy":null,"allow_edit_history":true,
                "message_content_edit_limit_seconds":"1200","message_content_delete_limit_seconds":0,
                "move_messages_within_stream_limit_seconds":-1,"move_messages_between_streams_limit_seconds":null}}]}""")
            reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            val policy = changes.filterIsInstance<Change.MessageRules>().single().policy
            assertEquals(HistoryAccess.None, policy.history)
            assertEquals(120L, policy.editLimit)
            assertEquals(600L, policy.deleteLimit)
            assertEquals(3600L, policy.move.withinLimit)
            assertNull(policy.move.acrossLimit)
        }
    }

    @Test fun `message settings send only the reviewed field including JSON unlimited and legacy history`() = runBlocking {
        MockWebServer().use { server ->
            fun reply(text: String) = server.enqueue(MockResponse.Builder().body(text).build())
            server.start()
            reply(fixture("profile"))
            val client = Zulip().connect(Account.create("office.example.org/", "alex@example.org", "test-key"), server.url("/").toString().dropLast(1))
            server.takeRequest()
            reply(queue.toString()); reply("{}")
            val before = requireNotNull(client.organizationDefaults().messages)
            assertEquals("POST", server.takeRequest().method)
            assertEquals("DELETE", server.takeRequest().method)
            suspend fun check(change: MessageSetting, body: String, level: Int = 525) {
                reply("""{"result":"success"}""")
                client.setMessageSetting(before, change, level)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals(body, request.body!!.utf8())
            }
            check(MessageSetting.Editing(false), "allow_message_editing=false")
            check(MessageSetting.History(HistoryAccess.Moves), "message_edit_history_visibility_policy=moves", 358)
            check(MessageSetting.History(HistoryAccess.None), "allow_edit_history=false", 357)
            check(MessageSetting.Limit(MessageLimit.Edit, 300), "message_content_edit_limit_seconds=300")
            check(MessageSetting.Limit(MessageLimit.Delete, null), "message_content_delete_limit_seconds=%22unlimited%22")
            check(MessageSetting.Limit(MessageLimit.Within, 60), "move_messages_within_stream_limit_seconds=60")
            check(MessageSetting.Limit(MessageLimit.Across, 86400), "move_messages_between_streams_limit_seconds=86400")
        }
    }

    @Test fun `edit deadline starts at send time and removing it restores the editor`() = runBlocking {
        var clock = 1_800_000_000L
        val demo = DemoClient({ fixture(it.removeSuffix(".json")) }, now = { clock })
        val chat = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        val id = demo.send(chat, "Before")
        suspend fun limit(seconds: Int?) {
            val panel = demo.organizationDefaults()
            demo.setMessageSetting(requireNotNull(panel.messages), MessageSetting.Limit(MessageLimit.Edit, seconds), panel.level)
        }
        limit(60)
        clock += 59
        demo.change(id, MessageChange.Edit("Before", "After"))
        clock++
        val edit = MessageChange.Edit("After", "Later")
        assertTrue(runCatching { demo.change(id, edit) }.exceptionOrNull() is ChatFailure)
        assertEquals("After", demo.source(id))
        limit(null)
        demo.change(id, edit)
        assertEquals("Later", demo.source(id))
    }

    @Test fun `demo honors editing restrictions and protects earlier content under moves only history`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val chat = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        val id = demo.send(chat, "First")
        demo.change(id, MessageChange.Edit("First", "Second"))
        suspend fun update(setting: MessageSetting) {
            val panel = demo.organizationDefaults()
            demo.setMessageSetting(requireNotNull(panel.messages), setting, panel.level)
        }
        update(MessageSetting.History(HistoryAccess.Moves))
        assertNull(demo.revisions(id).single().source)
        update(MessageSetting.Editing(false))
        assertTrue(runCatching { demo.change(id, MessageChange.Edit("Second", "Third")) }.exceptionOrNull() is ChatFailure)
        update(MessageSetting.History(HistoryAccess.None))
        assertTrue(runCatching { demo.revisions(id) }.exceptionOrNull() is ChatFailure)
        update(MessageSetting.History(HistoryAccess.All))
        assertEquals(listOf("First", "Second"), demo.revisions(id).map { it.source })
    }
}
