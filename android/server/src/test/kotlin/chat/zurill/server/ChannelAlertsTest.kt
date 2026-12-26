package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class ChannelAlertsTest {
    private val source = javaClass.getResource("/background-channels.json")!!.readText()
    private fun rules(text: String): ChannelAlerts {
        val data = json.parseToJsonElement(text).jsonObject
        return ChannelAlerts.from(data, data.getValue("unread_msgs").jsonObject, AlertScope(channels = true))
    }

    @Test fun `followed topics override muted channels and topic mutes override mobile defaults`() {
        val all = setOf(110L, 111L, 113L)
        assertEquals(all, rules(source).ids)
        val enabled = source.replace("push_notifications\": false", "push_notifications\": true")
        assertEquals(setOf(110L), rules(enabled.replace("visibility_policy\": 3", "visibility_policy\": 1")).ids)
        assertEquals(setOf(110L), rules(enabled.replace("visibility_policy\": 3", "visibility_policy\": 0")).ids)
        val unmuted = enabled.replace("visibility_policy\": 3", "visibility_policy\": 2")
        assertEquals(all, rules(unmuted).ids)
        assertEquals(setOf(110L), rules(unmuted.replace("push_notifications\": null", "push_notifications\": false")).ids)
        assertEquals(setOf(110L), rules(source.replace("topic_push_notifications\": true", "topic_push_notifications\": false")).ids)
        assertEquals(setOf(110L), rules(source.replace("is_muted\": true", "is_archived\": true, \"is_muted\": true")).ids)
        assertEquals(setOf(110L), rules(source.replace("20, \"is_muted", "30, \"is_muted")).ids)
    }

    @Test fun `check the latest destination including empty topics before notifying`() {
        val current = rules(source.replace("Inbox Layout", "").replace("Inbox layout", ""))
        fun matches(channel: Long, name: String) = current.matches(buildJsonObject {
            put("id", 113); put("stream_id", channel); put("subject", name)
        })
        assertTrue(matches(20, ""))
        assertFalse(matches(10, ""))
        assertFalse(matches(20, "(no topic)"))
    }

    @Test fun `reject incomplete settings and ambiguous notification overrides`() {
        for (invalid in listOf(source.replace("user_topics", "unknown"), source.replace("subscriptions", "unknown"),
            source.replace("user_settings", "unknown"), source.replace("null", "\"true\""),
            source.replace("[111, 113]", "[110, 113]"))) {
            assertEquals(Problem.Server, assertThrows(ChatFailure::class.java) { rules(invalid) }.problem)
        }
    }
}
