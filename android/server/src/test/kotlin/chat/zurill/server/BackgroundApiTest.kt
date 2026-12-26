package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class BackgroundApiTest {
    private val channelScope = AlertScope(channels = true)
    private val wordScope = AlertScope(words = true)
    private val mention = AlertTarget(110, null, topic = AlertTarget.topic(10, "Weekly planning"))
    private val direct = AlertTarget(112, setOf(1, 3))
    private val activity = AlertTarget(113, null, channel = true, topic = AlertTarget.topic(20, "Inbox layout"))
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private val snapshot = fixture("background-queue")
    private val messages = json.parseToJsonElement(fixture("messages")).jsonObject["messages"]!!.jsonArray
    private fun message(id: Int) = messages.single { it.jsonObject.number("id") == id.toLong() }.toString()
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.api() = Api(OkHttpClient(), url("/").toString().dropLast(1),
        Account.create("office.example.org", "alex@example.org", "test-key"))
    private fun MockWebServer.queue(value: String = snapshot) {
        reply(fixture("profile")); reply(value); reply("{}")
    }
    private fun MockWebServer.page(vararg rows: String) = reply("""{"result":"success","messages":[${rows.joinToString()}]}""")

    private fun String.capabilities(): JsonObject {
        val field = split('&').single { it.startsWith("client_capabilities=") }
        return json.parseToJsonElement(URLDecoder.decode(field.substringAfter('='), Charsets.UTF_8)).jsonObject
    }

    @Test fun `account totals use unmuted counts subtract hidden DMs and release every queue without reading messages`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.queue()
            assertEquals(UnreadTotal(4), api.unreadTotal(1))
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            val request = server.takeRequest()
            assertEquals("/api/v1/register", request.url.encodedPath)
            val fields = request.body!!.utf8()
            assertTrue("message" in fields && "update_message_flags" in fields && "muted_users" in fields)
            assertFalse("presence" in fields || "subscription" in fields)
            assertFalse("client_capabilities" in fields)
            assertEquals("DELETE", server.takeRequest().method)
            server.queue(snapshot.replace("\"muted_users\": []", "\"muted_users\": [{\"id\":3}]").replace("false", "true"))
            assertEquals(UnreadTotal(3, true), api.unreadTotal(1))
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun `a wrong account malformed count or old mute semantics never reports zero unread`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.reply(fixture("profile"))
            assertEquals(Problem.Credentials, (runCatching { api.unreadTotal(2) }.exceptionOrNull() as ChatFailure).problem)
            assertEquals(1, server.requestCount)
            server.takeRequest()
            for (bad in listOf(snapshot.replace("530", "212"), snapshot.replace("\"count\": 4", "\"count\": -1"),
                snapshot.replace("\"count\": 4", "\"count\": \"0\""), snapshot.replace("muted_users", "unknown"))) {
                server.queue(bad)
                assertTrue(runCatching { api.unreadTotal(1) }.exceptionOrNull() is ChatFailure)
                repeat(2) { server.takeRequest() }
                assertEquals("DELETE", server.takeRequest().method)
            }
        }
    }

    @Test fun `a dropped pooled connection retries only the initial alert profile GET`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val account = Account.create("office.example.org", "alex@example.org", "test-key")
            val retries = mutableListOf<Pair<String, Boolean>>()
            val zulip = Zulip(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                retries.add("${request.method} ${request.url.encodedPath}" to chain.retryOnConnectionFailure)
                val target = server.url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
                chain.proceed(request.newBuilder().url(target).build())
            }.build())
            server.queue()
            assertEquals(AlertCursor(113), zulip.backgroundAlerts(account, 1, null))
            retries.clear()
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.CloseSocket()).build())
            server.queue()
            server.page(message(110), message(112))
            assertEquals(AlertCursor(113, listOf(mention, direct)), zulip.backgroundAlerts(account, 1, AlertCursor(109)))
            assertEquals(listOf("GET /api/v1/users/me" to true, "POST /api/v1/register" to false,
                "DELETE /api/v1/events" to false, "GET /api/v1/messages" to false), retries)
            assertEquals(8, server.requestCount)
            repeat(3) { server.takeRequest() }
            val dropped = server.takeRequest()
            val recovered = server.takeRequest()
            assertEquals("/api/v1/users/me", dropped.url.encodedPath)
            assertTrue(dropped.exchangeIndex > 0)
            assertEquals(dropped.url, recovered.url)
            assertNotEquals(dropped.connectionIndex, recovered.connectionIndex)
        }
    }

    @Test fun `opting in skips old messages and checks never replay alerts`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.queue(snapshot.replace("\"max_message_id\": 113,", ""))
            server.page(message(113))
            val baseline = api.backgroundAlerts(1, null)
            assertEquals(AlertCursor(113), baseline)
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            assertTrue(server.takeRequest().body!!.utf8().contains("muted_users"))
            assertEquals("DELETE", server.takeRequest().method)
            assertEquals("newest", server.takeRequest().url.queryParameter("anchor"))
            server.queue()
            assertEquals(baseline, api.backgroundAlerts(1, baseline))
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun `checks are bounded to unread unmuted candidates and preserve DM participants`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.queue(); server.page(message(110), message(112))
            val next = api.backgroundAlerts(1, AlertCursor(109))
            assertEquals(AlertCursor(113, listOf(mention, direct)), next)
            repeat(3) { server.takeRequest() }
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("[110,112]", request.url.queryParameter("message_ids"))
            assertNull(request.url.queryParameter("anchor"))
            assertEquals("""[{"operator":"is","operand":"unread"},{"operator":"is","operand":"muted","negated":true}]""",
                request.url.queryParameter("narrow"))
            assertEquals(ConversationLink.Anchored(112, true, ConversationLink.Direct(setOf(1, 3))), next.target?.link())
            server.queue(); server.page(message(112))
            assertEquals(AlertCursor(113, direct), api.backgroundAlerts(1, next))
            server.queue(); server.page()
            assertEquals(AlertCursor(113), api.backgroundAlerts(1, next))
        }
    }

    @Test fun `only newly eligible messages get opted in details and raw Markdown never becomes a preview`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val rows = fixture("alert-previews")
            val all = AlertDetails(true, true, true)
            suspend fun check(details: AlertDetails, body: String = rows, before: AlertCursor = AlertCursor(109)): AlertCursor {
                server.queue(); server.reply(body)
                val next = api.backgroundAlerts(1, before, details = details)
                repeat(3) { server.takeRequest() }
                assertEquals(details.message.toString(), server.takeRequest().url.queryParameter("apply_markdown"))
                return next
            }
            assertEquals(AlertCursor(113, listOf(mention, direct)), check(AlertDetails()))
            assertTrue(check(all.forDelivery(false)).previews.isEmpty())
            val locked = check(AlertDetails(message = true, lockScreen = true).forDelivery(false)).previews.getValue(mention)
            assertEquals("New plan Results", locked.text)
            assertNull(locked.sender)
            assertNull(locked.thread)
            val result = check(all)
            val channel = result.previews.getValue(mention)
            assertEquals("Sam Rivera", channel.sender)
            assertEquals("#general › Weekly planning", channel.thread)
            assertEquals("New plan Results", channel.text)
            val dm = result.previews.getValue(direct)
            assertEquals(2, dm.directSize)
            assertNull(dm.thread)
            assertEquals("Review the patch", dm.text)
            assertTrue(check(all, before = result).previews.isEmpty())
            assertTrue(check(all, rows.replace("text/html", "text/x-markdown")).previews.values.all { it.text == null })
            assertTrue(check(AlertDetails(sender = true)).previews.values.all { it.sender != null && it.text == null && it.thread == null })
            val collapsed = check(all, rows.replace("\"mentioned\"", "\"mentioned\",\"collapsed\""))
            assertEquals(setOf(direct), collapsed.previews.keys)
        }
    }

    @Test fun `resume skips paused mentions DMs and word matches but keeps later messages in the first check`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val before = AlertCursor(110, AlertTarget(110, null))
            val dmTime = 1767078780L
            val wordTime = 1767078900L
            for ((time, target) in listOf(dmTime to activity, wordTime to null)) {
                server.queue(fixture("background-words")); server.page(message(110), message(112)); server.page(message(113))
                assertEquals(AlertCursor(113, target), api.backgroundAlerts(1, before, wordScope, time))
            }
            server.queue(); server.page(message(110), message(112))
            assertEquals(AlertCursor(113, AlertTarget(112, setOf(1, 3))), api.backgroundAlerts(1, before, resumedAt = dmTime - 1))
            server.queue(); server.page(message(110), message(112))
            val resumed = api.backgroundAlerts(1, before, resumedAt = dmTime)
            assertEquals(AlertCursor(113), resumed)
            server.queue()
            assertEquals(resumed, api.backgroundAlerts(1, resumed))
        }
    }

    @Test fun `resume requires a numeric message timestamp before advancing`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.queue(); server.page(message(112).replace("timestamp", "other"))
            val failure = runCatching { api.backgroundAlerts(1, AlertCursor(109), resumedAt = 123) }.exceptionOrNull()
            assertEquals(Problem.Server, (failure as ChatFailure).problem)
        }
    }

    @Test fun `muted users collapsed messages and wildcard mentions cannot trigger alerts`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val muted = snapshot.replace("\"muted_users\": []", "\"muted_users\": [{\"id\":3}]")
            server.queue(muted); server.page(message(110), message(112))
            assertEquals(mention, api.backgroundAlerts(1, AlertCursor(109)).target)
            for (flag in listOf("read", "wildcard_mentioned", "collapsed\",\"mentioned")) {
                server.queue(muted); server.page(message(110).replace("mentioned", flag), message(112))
                assertNull(api.backgroundAlerts(1, AlertCursor(109)).target)
            }
        }
    }

    @Test fun `check requires verified identity supported narrows and complete mute information`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.reply(fixture("profile"))
            assertEquals(Problem.Credentials, (runCatching { api.backgroundAlerts(2, null) }.exceptionOrNull() as ChatFailure).problem)
            assertEquals(1, server.requestCount)
            for (bad in listOf(snapshot.replace("530", "365"), snapshot.replace("muted_users", "missing"),
                snapshot.replace("pms", "missing"))) {
                server.queue(bad)
                assertTrue(runCatching { api.backgroundAlerts(1, null) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(10, server.requestCount)
        }
    }

    @Test fun `large queues inspect the newest hundred candidates plus every outstanding alert`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            server.queue(snapshot.replace("[110]", (1..110).toList().toString()))
            server.page(message(110), message(112))
            val next = api.backgroundAlerts(1, AlertCursor(5, listOf(AlertTarget(2, null), AlertTarget(5, null))))
            assertEquals(112L, next.target?.message)
            repeat(3) { server.takeRequest() }
            val ids = server.takeRequest().url.queryParameter("message_ids")!!
            assertEquals(listOf(2L, 5L) + (12L..110L) + 112L, json.decodeFromString<List<Long>>(ids))
        }
    }

    @Test fun `group DMs with a muted participant and messages sent by the reader are excluded`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val group = message(112).replace("\"display_recipient\":[", "\"display_recipient\":[{\"id\":9},")
            val before = AlertCursor(111)
            server.queue(); server.page(group)
            assertEquals(setOf(1L, 3L, 9L), api.backgroundAlerts(1, before).target?.participants)
            server.queue(snapshot.replace("\"muted_users\": []", "\"muted_users\": [{\"id\":9}]")); server.page(group)
            assertNull(api.backgroundAlerts(1, before).target)
            server.queue(); server.page(group.replace("\"sender_id\":3", "\"sender_id\":1"))
            assertNull(api.backgroundAlerts(1, before).target)
        }
    }

    @Test fun `word checks ask Zulip for alerted messages independently of channel push preferences`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val snapshot = fixture("background-words")
            server.queue(snapshot)
            assertEquals(AlertCursor(113), api.backgroundAlerts(1, null, wordScope))
            repeat(3) { server.takeRequest() }
            server.queue(snapshot); server.page(message(110), message(112)); server.page(message(113))
            val cursor = api.backgroundAlerts(1, AlertCursor(109), wordScope)
            assertEquals(AlertCursor(113, listOf(mention, direct, activity)), cursor)
            server.takeRequest()
            val form = server.takeRequest().body!!.utf8()
            assertTrue("user_topic" in form && "subscription" in form)
            assertFalse("alert_words" in form || "user_settings" in form)
            assertEquals(JsonPrimitive(false), form.capabilities()["notification_settings_null"])
            assertEquals("DELETE", server.takeRequest().method)
            assertEquals("[110,112]", server.takeRequest().url.queryParameter("message_ids"))
            val request = server.takeRequest().url
            assertEquals("[111,113]", request.queryParameter("message_ids"))
            assertEquals("""[{"operator":"is","operand":"unread"},{"operator":"is","operand":"muted","negated":true},{"operator":"is","operand":"alerted"}]""",
                request.queryParameter("narrow"))
            assertNull(request.queryParameter("anchor"))
            assertEquals("false", request.queryParameter("apply_markdown"))
            server.queue(snapshot); server.page(message(110), message(112)); server.page(message(113))
            assertEquals(cursor, api.backgroundAlerts(1, cursor, wordScope))
            server.queue(snapshot); server.page(); server.page()
            assertEquals(AlertCursor(113), api.backgroundAlerts(1, cursor, wordScope))
        }
    }

    @Test fun `alert words respect mutes moves and flags and cannot replay a muted arrival`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val snapshot = fixture("background-words").replace("\"max_message_id\": 113,", "")
            val row = message(113)
            for (policy in listOf(0, 1)) {
                server.queue(snapshot.replace("visibility_policy\": 2", "visibility_policy\": $policy"))
                val through = api.backgroundAlerts(1, AlertCursor(112), wordScope)
                assertEquals(AlertCursor(113), through)
                server.queue(snapshot)
                assertEquals(through, api.backgroundAlerts(1, through, wordScope))
            }
            for (bad in listOf(row.replace("has_alert_word", "mentioned"), row.replace("Inbox layout", "Moved"),
                row.replace("\"stream_id\":20", "\"stream_id\":10"), row.replace("\"sender_id\":2", "\"sender_id\":1"),
                row.replace("has_alert_word", "has_alert_word\",\"read"), row.replace("has_alert_word", "collapsed\",\"has_alert_word"))) {
                server.queue(snapshot); server.page(bad)
                assertEquals(AlertCursor(113), api.backgroundAlerts(1, AlertCursor(112), wordScope))
            }
            server.queue(snapshot.replace("\"muted_users\": []", "\"muted_users\": [{\"id\":2}]")); server.page(row)
            assertEquals(AlertCursor(113), api.backgroundAlerts(1, AlertCursor(112), wordScope))
            for (bad in listOf(listOf(row, row), listOf(message(111)))) {
                server.queue(snapshot); server.page(*bad.toTypedArray())
                assertEquals(Problem.Server, (runCatching { api.backgroundAlerts(1, AlertCursor(112), wordScope) }.exceptionOrNull() as ChatFailure).problem)
            }
        }
    }

    @Test fun `both alert options share one candidate budget and never double request a message`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val scope = AlertScope(channels = true, words = true)
            val snapshot = fixture("background-channels")
            server.queue(snapshot); server.page(message(112), message(113))
            assertEquals(113L, api.backgroundAlerts(1, AlertCursor(109), scope).target?.message)
            repeat(3) { server.takeRequest() }
            assertEquals("[110,111,112,113]", server.takeRequest().url.queryParameter("message_ids"))
            val busy = snapshot.replace("visibility_policy\": 3", "visibility_policy\": 2")
                .replace("[111, 113]", ((1..109).toList() + listOf(111, 113)).toString())
            server.queue(busy); server.page(message(112)); server.page(message(113))
            assertEquals(113L, api.backgroundAlerts(1, AlertCursor(0), scope).target?.message)
            repeat(3) { server.takeRequest() }
            assertEquals("[110,112]", server.takeRequest().url.queryParameter("message_ids"))
            val ids = server.takeRequest().url.queryParameter("message_ids")!!
            assertEquals((14L..109L).toList() + listOf(111L, 113L), json.decodeFromString<List<Long>>(ids))
        }
    }

    @Test fun `following a topic never replays seen messages when the server omits max message ID`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val channels = fixture("background-channels").replace("\"max_message_id\": 113,", "")
            server.queue(channels.replace("visibility_policy\": 3", "visibility_policy\": 1"))
            val muted = api.backgroundAlerts(1, AlertCursor(112), channelScope)
            assertEquals(AlertCursor(113), muted)
            server.queue(channels)
            assertEquals(muted, api.backgroundAlerts(1, muted, channelScope))
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun `channel checks are opt in and revalidate the destination and current flags`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = server.api()
            val channels = fixture("background-channels")
            val before = AlertCursor(109)
            server.queue(channels); server.page(message(112))
            assertEquals(112L, api.backgroundAlerts(1, before).target?.message)
            server.takeRequest()
            val personal = server.takeRequest().body!!.utf8()
            assertFalse("subscription" in personal)
            assertEquals(json.parseToJsonElement("""{"empty_topic_name":true,"notification_settings_null":false}"""), personal.capabilities())
            server.takeRequest()
            assertEquals("[112]", server.takeRequest().url.queryParameter("message_ids"))

            server.queue(channels); server.page(message(111), message(112), message(113))
            val next = api.backgroundAlerts(1, before, channelScope)
            assertEquals(AlertCursor(113, listOf(activity.copy(message = 111), direct, activity)), next)
            server.takeRequest()
            val form = server.takeRequest().body!!.utf8()
            for (field in listOf("user_topic", "subscription", "user_settings"))
                assertTrue(field in form)
            assertEquals(json.parseToJsonElement("""{"empty_topic_name":true,"user_settings_object":true,"notification_settings_null":true}"""),
                form.capabilities())
            assertEquals("DELETE", server.takeRequest().method)
            assertEquals("[110,111,112,113]", server.takeRequest().url.queryParameter("message_ids"))

            server.queue(channels); server.page(message(111), message(112))
            assertEquals(AlertCursor(113, listOf(activity.copy(message = 111), direct)), api.backgroundAlerts(1, next, channelScope))
            server.queue(channels); server.page(message(113))
            assertEquals(AlertCursor(113, activity), api.backgroundAlerts(1, next, channelScope))
            for (row in listOf(message(113).replace("Inbox layout", "Elsewhere"),
                message(113).replace("has_alert_word", "collapsed"), message(113).replace("has_alert_word", "read"))) {
                server.queue(channels); server.page(row)
                assertNull(api.backgroundAlerts(1, next, channelScope).target)
            }
            server.queue(channels.replace("topic_push_notifications\": true", "topic_push_notifications\": false")); server.page()
            assertNull(api.backgroundAlerts(1, next, channelScope).target)
        }
    }
}
