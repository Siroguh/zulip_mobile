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
    private fun MockWebServer.client() = Zulip(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.isHttps && request.url.host == "office.example.org")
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
                "fetch_event_types=[]", "include_subscribers=false", """client_capabilities={"bulk_message_deletion":true}"""), fields)
            for (cursor in listOf("-1", "1", "7", "8", "9", "12")) {
                val poll = server.takeRequest()
                assertEquals("GET", poll.method)
                assertEquals("/api/v1/events", poll.url.encodedPath)
                assertEquals("demo-queue", poll.url.queryParameter("queue_id"))
                assertEquals(cursor, poll.url.queryParameter("last_event_id"))
                assertNull(poll.url.queryParameter("dont_block"))
            }
            val cleanup = server.takeRequest()
            assertEquals("DELETE", cleanup.method)
            assertEquals("queue_id=demo-queue", cleanup.body!!.utf8())
        }
    }

    @Test fun `expiry and rate limits reach the caller and recollection starts fresh`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val events = server.client().alertEvents(account)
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
