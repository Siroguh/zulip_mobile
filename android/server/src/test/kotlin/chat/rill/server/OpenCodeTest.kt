package chat.rill.server

import chat.rill.core.*
import java.util.UUID
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Credentials
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class OpenCodeTest {
    private val fixtures = json.parseToJsonElement(javaClass.getResource("/opencode-compose.json")!!.readText()).jsonObject
    private val request = WritingRequest("dm:2", "Pat", "Confirm receipt", UUID.fromString("11111111-2222-4333-8444-555555555555"))
    private val link = "https://writer.example.org/auth/connect/test-code"

    private fun MockWebServer.client() = OpenCode(OkHttpClient.Builder().addInterceptor { chain ->
        val original = chain.request()
        check(original.url.isHttps && original.url.host == "writer.example.org")
        chain.proceed(original.newBuilder().url(url(original.url.encodedPath).newBuilder()
            .encodedQuery(original.url.encodedQuery).build()).build())
    })

    private fun MockWebServer.reply(key: String, edit: (String) -> String = { it }) =
        enqueue(MockResponse.Builder().body(edit(fixtures.getValue(key).toString())).build())

    @Test fun `CLI QR and printed link redeem the same code at the confirmed HTTPS server`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val qr = fixtures.getValue("qr").toString()
            val origin = "https://writer.example.org:8443"
            val path = "/auth/connect/Test-0123456789_ABCDEF"
            for (bad in listOf("{", "{}", qr.replace("https:", "http:"), qr.replace("Test-", "../"),
                    qr.replace(origin, "$origin/other"), qr.replace(origin, "$origin?token=1"),
                    qr.replace(origin, "$origin\",\"https://other.example.org"))) {
                assertNull(OpenCode.pairingOrigin(bad))
                assertTrue(runCatching { client.pair(bad) }.isFailure)
            }
            assertEquals(origin, OpenCode.pairingOrigin(qr))
            assertEquals(0, server.requestCount)
            server.reply("pair")
            assertEquals(origin, client.pair(qr).origin)
            val scan = server.takeRequest()
            assertEquals(path, scan.url.encodedPath)
            assertNull(scan.headers["Authorization"])
            server.enqueue(MockResponse.Builder().code(401).build())
            val error = runCatching { client.pair(origin + path) }.exceptionOrNull()
            assertEquals(WritingIssue.PairRejected, (error as PairingFailure).issue)
            assertEquals(path, server.takeRequest().url.encodedPath)
        }
    }

    @Test fun `network and certificate errors have distinct pairing guidance`() = runBlocking {
        for ((failure, issue) in listOf(java.net.UnknownHostException() to WritingIssue.PairNetwork,
                javax.net.ssl.SSLHandshakeException("test") to WritingIssue.PairTls)) {
            val client = OpenCode(OkHttpClient.Builder().addInterceptor { throw failure })
            val error = runCatching { client.pair(link) }.exceptionOrNull()
            assertEquals(issue, (error as PairingFailure).issue)
        }
    }

    @Test fun `pair and hand off without chat data then follow cursors to final text only`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            server.reply("pair")
            val connection = client.pair(link)
            val pair = server.takeRequest()
            assertEquals("/auth/connect/test-code", pair.url.encodedPath)
            assertEquals("application/json", pair.headers["Accept"])
            assertNull(pair.headers["Authorization"])
            val auth = Credentials.basic("opencode", "synthetic-only")
            assertEquals("https://writer.example.org:8443", OpenCode.pairingOrigin(link.replace(".org/", ".org:8443/")))
            server.reply("info")
            assertEquals("2.6.6", client.version(connection))
            val test = server.takeRequest()
            assertEquals("GET", test.method)
            assertEquals("/api/info", test.url.encodedPath)
            assertEquals(auth, test.headers["Authorization"])
            repeat(2) {
                server.reply("created")
                server.reply("queued")
                client.submit(connection, request)
                val create = server.takeRequest()
                assertEquals("/api/session", create.url.encodedPath)
                assertEquals(auth, create.headers["Authorization"])
                val session = json.parseToJsonElement(create.body!!.utf8()).jsonObject
                assertEquals("ses_${request.id}", session.string("id"))
                assertEquals("deny", session.getValue("permissions").jsonArray.single().jsonObject.string("effect"))
                val prompt = server.takeRequest()
                assertEquals("/api/session/ses_${request.id}/prompt", prompt.url.encodedPath)
                assertEquals(auth, prompt.headers["Authorization"])
                val body = json.parseToJsonElement(prompt.body!!.utf8()).jsonObject
                assertEquals("msg_${request.id}", body.string("id"))
                assertTrue(body.string("text")!!.endsWith(request.instruction))
                assertFalse(body.toString().contains(request.destination) || body.toString().contains(request.label))
            }
            server.reply("running")
            assertNull(client.answer(connection, request))
            val poll = server.takeRequest()
            assertEquals("/api/session/ses_${request.id}/message", poll.url.encodedPath)
            assertEquals(auth, poll.headers["Authorization"])
            server.reply("running") { it.replace("\"cursor\":{}", "\"cursor\":{\"next\":\"a+b&c\"}") }
            server.reply("completed")
            assertEquals("Received, thanks!", client.answer(connection, request))
            assertEquals("asc", server.takeRequest().url.queryParameter("order"))
            val next = server.takeRequest().url
            assertNull(next.queryParameter("order"))
            assertEquals("a+b&c", next.queryParameter("cursor"))
        }
    }

    @Test fun `reject insecure pairing links redirects mismatched prompts and interrupted responses`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            for (bad in listOf(link.replace("https", "http"), link.replace("writer", "name@writer"), "$link?t=1", "$link/other")) {
                assertTrue(runCatching { client.pair(bad) }.isFailure)
            }
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", link).build())
            server.reply("pair")
            assertTrue(runCatching { client.pair(link) }.isFailure)
            assertEquals(1, server.requestCount)
            val connection = client.pair(link)
            server.reply("running") { it.replace("msg_${request.id}", "msg_other") }
            assertTrue(runCatching { client.answer(connection, request) }.exceptionOrNull() is GenerationFailed)
            server.reply("running") { it.replace("\"cursor\":{}", "\"cursor\":{\"next\":\"more\"}") }
            server.reply("completed") { it.replace("succeeded", "interrupted") }
            assertTrue(runCatching { client.answer(connection, request) }.exceptionOrNull() is GenerationFailed)
        }
    }
}
