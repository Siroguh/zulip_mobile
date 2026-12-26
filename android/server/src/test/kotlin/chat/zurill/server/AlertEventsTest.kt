package chat.zurill.server

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.take
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.SocketEffect
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder
import java.util.concurrent.TimeUnit

class AlertEventsTest {
    private val account = Account.create("office.example.org", "alex@example.org", "test-key")
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private fun MockWebServer.reply(body: String, code: Int = 200) = enqueue(MockResponse.Builder().code(code).body(body).build())
    private fun MockWebServer.batch(events: String) = reply("""{"result":"success","events":[$events]}""")
    // Drop after headers, beyond OkHttp's automatic recovery of stale pooled connections.
    private fun MockWebServer.dropResponse(body: String) = enqueue(MockResponse.Builder().body(body)
        .onResponseBody(SocketEffect.CloseSocket()).build())
    private fun MockWebServer.assertPoll(cursor: String, probe: Boolean = false) {
        val poll = takeRequest()
        assertEquals("GET", poll.method)
        assertEquals("/api/v1/events", poll.url.encodedPath)
        assertEquals("demo-queue", poll.url.queryParameter("queue_id"))
        assertEquals(cursor, poll.url.queryParameter("last_event_id"))
        assertEquals(if (probe) "true" else null, poll.url.queryParameter("dont_block"))
    }
    private fun MockWebServer.client(pollTimeouts: MutableList<Pair<Int, Long>>? = null) = Zulip(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.isHttps && request.url.host == "office.example.org")
        if (request.method == "GET") pollTimeouts?.add(chain.readTimeoutMillis() to
            TimeUnit.NANOSECONDS.toMillis(chain.call().timeout().timeoutNanos()))
        val target = url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
        chain.proceed(request.newBuilder().url(target).build())
    }.build())

    @Test fun `catch up before polling and recheck once per message read or delete batch`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("queue"))
            server.batch("""{"id":1,"type":"heartbeat"}""")
            server.reply(fixture("direct-alert-events"))
            server.batch("""{"id":6,"type":"message"},{"id":8,"type":"update_message_flags","flag":"starred","op":"add"}""")
            server.batch("""{"id":9,"type":"update_message_flags","flag":"read","op":"add","all":true,"messages":[]}""")
            server.batch("""{"id":12,"type":"update_message_flags","flag":"read","op":"remove","all":false,"messages":[114]}""")
            server.batch("""{"id":13,"type":"delete_message","message_ids":[114,115]}""")
            server.reply("{}")
            val checks = mutableListOf<Int>()
            withTimeout(5_000) { server.client().alertEvents(account).take(5).collect { checks.add(server.requestCount) } }
            assertEquals(listOf(1, 3, 5, 6, 7), checks)
            assertEquals(8, server.requestCount)
            val registration = server.takeRequest()
            assertEquals("POST", registration.method)
            assertEquals("/api/v1/register", registration.url.encodedPath)
            assertNotNull(registration.headers["Authorization"])
            val fields = URLDecoder.decode(registration.body!!.utf8(), "UTF-8").split('&').toSet()
            assertEquals(setOf("""event_types=["message","update_message_flags","delete_message"]""",
                "fetch_event_types=[]", "include_subscribers=false",
                """client_capabilities={"bulk_message_deletion":true,"notification_settings_null":false}"""), fields)
            for (cursor in listOf("-1", "1", "7", "8", "9", "12")) server.assertPoll(cursor)
            val cleanup = server.takeRequest()
            assertEquals("DELETE", cleanup.method)
            assertEquals("queue_id=demo-queue", cleanup.body!!.utf8())
        }
    }

    @Test fun `an empty recovery poll confirms once without another check or a cursor change`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("direct-alert-queue"))
            server.dropResponse(fixture("direct-alert-empty"))
            server.reply(fixture("direct-alert-empty"))
            server.batch("""{"id":3,"type":"heartbeat"}""")
            server.reply(fixture("direct-alert-events"))
            server.reply("{}")
            val recovered = mutableListOf<Int>()
            val checks = mutableListOf<Int>()
            withTimeout(5_000) {
                server.client().alertEvents(account) { recovered += server.requestCount }
                    .take(2).collect { checks += server.requestCount }
            }
            assertEquals(listOf(3), recovered)
            assertEquals(listOf(1, 5), checks)
            assertEquals("POST", server.takeRequest().method)
            repeat(2) { server.assertPoll("1", probe = true) }
            server.assertPoll("1")
            server.assertPoll("3")
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `a nonempty recovery poll confirms before signaling and advances the next long poll`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("direct-alert-queue"))
            server.reply(fixture("direct-alert-events"))
            server.batch("""{"id":8,"type":"delete_message","message_ids":[114]}""")
            server.reply("{}")
            val order = mutableListOf<String>()
            withTimeout(5_000) {
                server.client().alertEvents(account) { order += "recovered" }.take(3).collect { order += "check" }
            }
            assertEquals(listOf("check", "recovered", "check", "check"), order)
            assertEquals("POST", server.takeRequest().method)
            server.assertPoll("1", probe = true)
            server.assertPoll("7")
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `an invalid recovery poll never confirms a connection`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("direct-alert-queue"))
            server.reply(fixture("direct-alert-empty").replace("demo-queue", "another-queue"))
            server.reply("{}")
            var checks = 0
            val failure = runCatching { server.client().alertEvents(account) { fail() }.collect { checks++ } }.exceptionOrNull() as ChatFailure
            assertEquals(Problem.Server, failure.problem)
            assertEquals(1, checks)
            assertEquals("POST", server.takeRequest().method)
            server.assertPoll("1", probe = true)
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `dropped polls reuse the queue and cursor and a heartbeat resets the retry budget`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("direct-alert-queue"))
            val heartbeat = """{"result":"success","msg":"","events":[{"id":3,"type":"heartbeat"}]}"""
            server.dropResponse(heartbeat)
            server.reply(heartbeat)
            repeat(2) { server.dropResponse(fixture("direct-alert-events")) }
            server.reply(fixture("direct-alert-events"))
            server.reply("{}")
            val timeouts = mutableListOf<Pair<Int, Long>>()
            val checks = mutableListOf<Int>()
            withTimeout(8_000) { server.client(timeouts).alertEvents(account).take(2).collect { checks.add(server.requestCount) } }
            assertEquals(listOf(1, 6), checks)
            assertEquals(List(5) { 90_000 to 90_000L }, timeouts)
            assertEquals(7, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
            for (cursor in listOf("1", "1", "3", "3", "3")) server.assertPoll(cursor)
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `persistent drops give up after two retries and release the queue`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("queue").replace(":90", ":120"))
            repeat(3) { server.dropResponse(fixture("direct-alert-events")) }
            server.reply("{}")
            val timeouts = mutableListOf<Pair<Int, Long>>()
            var checks = 0
            val failure = withTimeout(8_000) {
                runCatching { server.client(timeouts).alertEvents(account).collect { checks++ } }.exceptionOrNull()
            } as ChatFailure
            assertEquals(Problem.Network, failure.problem)
            assertEquals(List(3) { 120_000 to 120_000L }, timeouts)
            assertEquals(1, checks)
            assertEquals(5, server.requestCount)
            assertEquals(listOf("POST", "GET", "GET", "GET", "DELETE"), List(5) { server.takeRequest().method })
        }
    }

    @Test fun `a dropped registration is not replayed`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.dropResponse(fixture("direct-alert-queue"))
            val failure = withTimeout(5_000) {
                runCatching { server.client().alertEvents(account).collect { fail() } }.exceptionOrNull()
            } as ChatFailure
            assertEquals(Problem.Network, failure.problem)
            assertEquals(1, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
        }
    }

    @Test fun `expiry and rate limits reach the caller and recollection starts fresh`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val events = server.client().alertEvents(account) { fail("expiry and throttling cannot confirm recovery") }
            server.reply(fixture("queue"))
            server.reply(fixture("expired-queue"), 400)
            var checks = 0
            assertTrue(runCatching { events.collect { checks++ } }.exceptionOrNull() is ExpiredQueue)
            assertEquals(2, server.requestCount)
            server.reply(fixture("queue").replace("demo-queue", "replacement"))
            server.reply("""{"result":"error","retry-after":2.5}""", 429)
            server.reply("{}")
            val failure = runCatching { events.collect { checks++ } }.exceptionOrNull() as ChatFailure
            assertEquals(Problem.RateLimit, failure.problem)
            assertEquals(2_500L, failure.retryInMillis)
            assertEquals(2, checks)
            assertEquals(5, server.requestCount)
            assertEquals(listOf("POST", "GET", "POST", "GET"), List(4) { server.takeRequest().method })
            assertEquals("queue_id=replacement", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `cancellation interrupts the long poll and releases its queue`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("queue"))
            server.enqueue(MockResponse.Builder().onResponseStart(SocketEffect.Stall).build())
            server.reply("{}")
            val job = launch(Dispatchers.IO) { server.client().alertEvents(account).collect() }
            assertEquals("POST", server.takeRequest(5, TimeUnit.SECONDS)?.method)
            assertEquals("GET", server.takeRequest(5, TimeUnit.SECONDS)?.method)
            withTimeout(5_000) { job.cancelAndJoin() }
            assertEquals("DELETE", server.takeRequest(1, TimeUnit.SECONDS)?.method)
        }
    }

    @Test fun `invalid registration cursor fails before catch up and still releases the queue`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply("""{"result":"success","queue_id":"incomplete"}""")
            server.reply("{}")
            val failure = runCatching { server.client().alertEvents(account).collect { fail() } }.exceptionOrNull() as ChatFailure
            assertEquals(Problem.Server, failure.problem)
            assertEquals(2, server.requestCount)
            assertEquals("POST", server.takeRequest().method)
            assertEquals("queue_id=incomplete", server.takeRequest().body!!.utf8())
        }
    }
}
