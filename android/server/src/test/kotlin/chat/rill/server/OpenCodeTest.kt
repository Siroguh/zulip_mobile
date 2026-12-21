package chat.rill.server

import chat.rill.core.*
import java.nio.file.Files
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
            val another = WritingRequest("channel:9", "Private topic", "  Escribe en español.\n\n\"Gracias\" 🚀\n")
            for (item in listOf(request, request, another)) {
                fun ids(text: String) = text.replace(request.id.toString(), item.id.toString())
                server.reply("location")
                server.reply("created", ::ids)
                server.reply("queued", ::ids)
                client.submit(connection, item)
                val location = server.takeRequest()
                assertEquals("GET", location.method)
                assertEquals("/api/location", location.url.encodedPath)
                assertEquals(1, location.url.querySize)
                assertEquals("/home/writer/zulip-opencode", location.url.queryParameter("location[directory]"))
                assertEquals(auth, location.headers["Authorization"])
                val create = server.takeRequest()
                assertEquals("POST", create.method)
                assertEquals("/api/session", create.url.encodedPath)
                assertNull(create.url.query)
                assertEquals(auth, create.headers["Authorization"])
                val session = json.parseToJsonElement(create.body!!.utf8()).jsonObject
                assertEquals(json.parseToJsonElement(ids(fixtures.getValue("create").toString())), session)
                val prompt = server.takeRequest()
                assertEquals("POST", prompt.method)
                assertEquals("/api/session/ses_${item.id}/prompt", prompt.url.encodedPath)
                assertNull(prompt.url.query)
                assertEquals(auth, prompt.headers["Authorization"])
                val body = json.parseToJsonElement(prompt.body!!.utf8()).jsonObject
                assertEquals(buildJsonObject {
                    put("id", "msg_${item.id}")
                    put("text", "Write a Zulip message for me in the language of my instruction unless specified.\n\n${item.instruction}")
                }, body)
                if (item === request) assertEquals(fixtures.getValue("prompt"), body)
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

    @Test fun `unavailable directory or stale session blocks the prompt even on retry`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val connection = WriterConnection("https://writer.example.org", "synthetic-only")
            server.reply("location"); server.reply("created"); server.reply("queued")
            client.submit(connection, request)
            repeat(3) { server.takeRequest() }
            suspend fun rejected(vararg paths: String) {
                val before = server.requestCount
                val failure = runCatching { client.submit(connection, request) }.exceptionOrNull()
                assertTrue(failure is WritingSessionFailure)
                assertEquals(before + paths.size, server.requestCount)
                for (path in paths) assertEquals("/api/$path", server.takeRequest().url.encodedPath)
            }
            server.enqueue(MockResponse.Builder().code(404).build())
            rejected("location")
            server.reply("location") { "{}" }
            rejected("location")
            server.reply("location") { it.replace("/home/writer/zulip-opencode", "/home/writer") }
            rejected("location")
            server.reply("location")
            server.enqueue(MockResponse.Builder().code(400).build())
            rejected("location", "session")
            val valid = fixtures.getValue("created").jsonObject.getValue("data").jsonObject
            for (bad in listOf(valid - "id", valid + ("id" to JsonPrimitive("ses_other")), valid - "location",
                valid + ("location" to JsonNull), valid + ("location" to buildJsonObject {}), valid - "permissions",
                valid + ("permissions" to JsonArray(emptyList()))) +
                listOf("/home/writer", "/home/writer/zulip-opencode-2", "/home/writer/zulip-opencode/..", "zulip-opencode").map { path ->
                    valid + ("location" to buildJsonObject { put("directory", path) })
                }) {
                server.reply("location")
                server.reply("created") { buildJsonObject { put("data", JsonObject(bad)) }.toString() }
                rejected("location", "session")
            }
        }
    }

    @Test fun `ordered session rules allow tools and reads but constrain normalized edit targets`() {
        val rules = fixtures.getValue("create").jsonObject.getValue("permissions").jsonArray.map { it.jsonObject }
        // V2 matches the whole resource; * includes slashes, and the last match wins.
        fun matches(pattern: String, input: String) = pattern.split('*').joinToString(".*") { Regex.escape(it) }
            .toRegex().matches(input.replace('\\', '/'))
        fun effect(action: String, path: String) = rules.last {
            matches(it.string("action")!!, action) && matches(it.string("resource")!!, path)
        }.string("effect")
        val root = "/home/writer/zulip-opencode"
        for (path in listOf("reply.md", "folder/sub/file", "$root/folder/file", "..notes"))
            assertEquals(path, "allow", effect("edit", path))
        for (path in listOf("..", "../file", "..\\file", "folder/..", "folder/../../file", "$root/../file",
            "/home/writer/other", "$root-copy/file", "/tmp/outside")) {
            assertEquals(path, "deny", effect("edit", path))
            assertEquals(path, "allow", effect("read", path))
        }
        for (action in listOf("shell", "external_directory", "execute", "browser_open", "subagent", "read"))
            assertEquals("allow", effect(action, "*"))
        val base = Files.createTempDirectory("rill-writer")
        try {
            val inside = Files.createDirectory(base.resolve("inside"))
            val outside = Files.createFile(base.resolve("outside"))
            val link = Files.createSymbolicLink(inside.resolve("link"), outside)
            // External symlinks are presented to the edit rule as canonical absolute paths.
            assertEquals("deny", effect("edit", link.toRealPath().toString()))
        } finally { base.toFile().deleteRecursively() }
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
