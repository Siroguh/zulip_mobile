package chat.zurill.server

import chat.zurill.core.*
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
    private val workspace = checkNotNull(WriterWorkspace.from("sample"))
    private val root = "/home/sample/zulip-opencode"
    private val writer = WriterConnection("https://writer.example.org", "synthetic-only", workspace)
    private val blob = "blob_0123456789abABCDEFGHIJKLMN"

    private fun MockWebServer.client() = OpenCode(OkHttpClient.Builder().addInterceptor { chain ->
        val original = chain.request()
        check(original.url.isHttps && original.url.host == "writer.example.org")
        chain.proceed(original.newBuilder().url(url(original.url.encodedPath).newBuilder()
            .encodedQuery(original.url.encodedQuery).build()).build())
    })

    private fun MockWebServer.reply(key: String, edit: (String) -> String = { it }) =
        enqueue(MockResponse.Builder().body(edit(fixtures.getValue(key).toString())).build())

    private fun MockWebServer.history(key: String, edit: (String) -> String = { it }) {
        reply("created") // GET session returns the same data envelope as creation.
        reply(key, edit)
    }

    @Test fun `unconfigured connections cannot reach the server and a moved session cannot supply files`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val legacy = WriterConnection(writer.origin, writer.token, null)
            assertTrue(runCatching { client.version(legacy) }.exceptionOrNull() is WritingSessionFailure)
            assertTrue(runCatching { client.submit(legacy, request) }.exceptionOrNull() is WritingSessionFailure)
            assertTrue(runCatching { client.answerWithFiles(legacy, request.accepted()) }.exceptionOrNull() is WritingSessionFailure)
            assertEquals(0, server.requestCount)
            for (field in listOf(root, "$root/*")) {
                server.reply("created") { it.replaceFirst(field, "/home/other/zulip-opencode") }
                assertTrue(runCatching { client.answerWithFiles(writer, request.accepted()) }.exceptionOrNull() is WritingSessionFailure)
                val get = server.takeRequest()
                assertEquals("GET", get.method)
                assertEquals("/api/session/ses_${request.id}", get.url.encodedPath)
            }
            assertEquals(2, server.requestCount)
            server.history("toolFiles") { it.replace("\"type\":\"synthetic\"", "\"type\":\"location-switched\"") }
            server.reply("completed")
            val moved = client.answerWithFiles(writer, request.accepted())!!
            assertTrue(moved.omitted)
            assertEquals(listOf("result.txt", "archive.zip"), moved.files.map { it.name })
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun `another pairing pins its own directory across retries permissions and relative file reads`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val directory = "/home/test_user-2/zulip-opencode"
            fun relocate(text: String) = text.replace(root, directory)
            server.reply("pair")
            val other = client.pair(link, checkNotNull(WriterWorkspace.from("test_user-2")))
            assertEquals(directory, other.workspace!!.directory)
            assertNull(server.takeRequest().url.query)
            repeat(2) {
                server.reply("location", ::relocate); server.reply("created", ::relocate); server.reply("queued")
                client.submit(other, request)
                assertEquals(directory, server.takeRequest().url.queryParameter("location[directory]"))
                assertEquals(json.parseToJsonElement(relocate(fixtures.getValue("create").toString())),
                    json.parseToJsonElement(server.takeRequest().body!!.utf8()))
                assertEquals(fixtures["prompt"], json.parseToJsonElement(server.takeRequest().body!!.utf8()))
            }
            server.reply("created", ::relocate)
            server.reply("diskOutputs") { it.replace("$root/note.txt", "note.txt") }
            server.enqueue(MockResponse.Builder().body("note").build())
            val answer = client.answerWithFiles(other, request.accepted())!!
            assertTrue(answer.omitted)
            assertEquals("note.txt", answer.files.single().name)
            repeat(2) { server.takeRequest() }
            val read = server.takeRequest().url
            assertEquals("/api/fs/read/note.txt", read.encodedPath)
            assertEquals(directory, read.queryParameter("location[directory]"))
        }
    }

    @Test fun `selected bytes go only to the same verified prompt on retry`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val selected = WritingRequest(request.destination, request.label, request.instruction, request.id, inputs = listOf(
                WritingFile("notes.txt", "text/plain", "notes".toByteArray()),
                WritingFile("source.zip", "application/zip", byteArrayOf(80, 75, 3, 4))))
            repeat(2) {
                server.reply("location"); server.reply("created"); server.reply("queued")
                client.submit(writer, selected)
                assertEquals("/api/location", server.takeRequest().url.encodedPath)
                assertEquals(fixtures["create"], json.parseToJsonElement(server.takeRequest().body!!.utf8()))
                val prompt = server.takeRequest()
                assertEquals("/api/session/ses_${request.id}/prompt", prompt.url.encodedPath)
                assertEquals(fixtures["promptWithFiles"], json.parseToJsonElement(prompt.body!!.utf8()))
            }
        }
    }

    @Test fun `completed turn includes earlier tool files and verified generated blob but no private reads`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            server.history("toolFiles"); server.reply("completed"); server.reply("generatedAssets")
            server.enqueue(MockResponse.Builder().body("%PDF").build())
            server.reply("imageBlob")
            val png = byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10)
            server.enqueue(MockResponse.Builder().body(okio.Buffer().write(png)).build())
            val answer = client.answerWithFiles(writer, request)!!
            assertEquals("Received, thanks!", answer.text)
            assertFalse(answer.omitted)
            assertEquals(listOf("result.txt", "archive.zip", "receipt.pdf", "chart.png"), answer.files.map { it.name })
            assertEquals(listOf("text/plain", "application/zip", "application/pdf", "image/png"), answer.files.map { it.mime })
            assertArrayEquals("hello".toByteArray(), answer.files[0].bytes())
            assertArrayEquals(byteArrayOf(80, 75, 3, 4), answer.files[1].bytes())
            assertArrayEquals("%PDF".toByteArray(), answer.files[2].bytes())
            assertArrayEquals(png, answer.files[3].bytes())
            assertEquals("/api/session/ses_${request.id}", server.takeRequest().url.encodedPath)
            assertEquals("experimental-media-uri", server.takeRequest().headers["X-OpenCode-Capabilities"])
            assertEquals("stop", server.takeRequest().url.queryParameter("cursor"))
            for (path in listOf("session/ses_${request.id}/asset?source=generated",
                "media/315d429b7714cedb6ad04ac31240145257692630457f3c88253c5beceac76027", "blob/$blob", "blob/$blob/content")) {
                val get = server.takeRequest()
                assertEquals("/api/experimental/$path", get.url.encodedPath + (get.url.encodedQuery?.let { "?$it" } ?: ""))
                assertEquals(Credentials.basic("opencode", writer.token), get.headers["Authorization"])
                assertEquals("GET", get.method)
            }
        }
    }

    @Test fun `no attachment requests before success or after interruption or another prompt`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            server.history("toolFiles") { it.replace("\"next\":\"stop\"", "") }
            assertNull(client.answerWithFiles(writer, request))
            for ((before, after) in listOf("succeeded" to "interrupted", "stop" to "length", "assistant" to "user")) {
                server.history("toolFiles")
                server.reply("completed") { it.replace(before, after) }
                assertTrue(runCatching { client.answerWithFiles(writer, request) }.exceptionOrNull() is GenerationFailed)
            }
            assertEquals(11, server.requestCount)
        }
    }

    @Test fun `file only turn ignores input echoes links and nested read results`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val selected = WritingRequest(request.destination, request.label, request.instruction, request.id,
                inputs = listOf(WritingFile("input.txt", "text/plain", "hello".toByteArray())))
            server.history("toolFiles") { it.replace("\"synthetic\"", "\"system\"")
                .replace("\"read\"", "\"execute\"").replace("media:315d", "https://other.invalid/315d") }
            server.reply("completed") { it.replace("Received, thanks!", "") }
            val result = server.client().answerWithFiles(writer, selected)!!
            assertEquals("", result.text)
            assertTrue(result.omitted)
            assertEquals("archive.zip", result.files.single().name)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `invalid session assets unverified blobs redirects and hash mismatches preserve text`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            fun history() {
                server.history("toolFiles")
                server.reply("completed")
            }
            suspend fun omitted(count: Int) {
                val before = server.requestCount
                val result = client.answerWithFiles(writer, request)!!
                assertTrue(result.omitted)
                assertEquals("Received, thanks!", result.text)
                assertEquals(listOf("result.txt", "archive.zip"), result.files.map { it.name })
                assertEquals(before + count, server.requestCount)
            }
            for ((field, value) in listOf("msg_generated" to "msg_another", "ses_${request.id}" to "ses_other",
                "\"generated\"" to "\"user\"", blob to "../elsewhere")) {
                history()
                server.reply("generatedAssets") { it.replace(field, value) }
                server.enqueue(MockResponse.Builder().body("other").build())
                omitted(5)
            }
            for ((field, value) in listOf("ses_${request.id}" to "ses_other", blob to "blob_000000000000ABCDEFGHIJKLMN",
                "image/png" to "image/jpeg", "\"bytes\":8" to "\"bytes\":${WRITING_BYTE_LIMIT - 8}")) {
                history()
                server.reply("generatedAssets")
                server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://other.invalid/").build())
                server.reply("imageBlob") { it.replace(field, value) }
                omitted(6)
            }
            history()
            server.reply("generatedAssets")
            server.enqueue(MockResponse.Builder().code(404).build())
            server.reply("imageBlob")
            server.enqueue(MockResponse.Builder().chunkedBody("more than eight bytes", 3).build())
            omitted(7)
        }
    }

    @Test fun `only completed explicit file content counts and inline data stays within the output budget`() = runBlocking {
        suspend fun OpenCodeFiles.inlineOnly() = answer("done", { throw AssertionError("unexpected metadata") },
            { _, _ -> throw AssertionError("unexpected download") }, { _, _ -> throw AssertionError("unexpected path") })
        val files = OpenCodeFiles("ses_${request.id}", emptyList(), workspace)
        fun tool(name: String, status: String, vararg uris: String) = buildJsonObject {
            put("type", "tool")
            put("name", name)
            putJsonObject("state") {
                put("status", status)
                putJsonArray("content") {
                    for (uri in uris) addJsonObject {
                        put("type", "file"); put("mime", "image/png"); put("uri", uri)
                    }
                }
            }
        }
        val png = "data:image/png;base64,iVBORw0KGgo="
        files.collect(buildJsonArray {
            add(tool("generate_image", "error", png))
            add(tool("generate_image", "running", png))
            add(tool("files.read", "completed", png))
            add(tool("generate_image", "completed", "file:///example/chart.png", "data:image/png;base64,!!!!",
                "data:image/png;base64," + "A".repeat(4 * (WRITING_BYTE_LIMIT / 3 + 1)), png))
        })
        val answer = files.inlineOnly()
        assertTrue(answer.omitted)
        assertEquals("image/png", answer.files.single().mime)
        assertTrue(answer.files.single().name.endsWith(".png"))
        val many = OpenCodeFiles("ses_${request.id}", emptyList(), workspace)
        many.collect(buildJsonArray { repeat(WRITING_FILE_LIMIT + 1) { add(tool("generate_image", "completed", png)) } })
        val capped = many.inlineOnly()
        assertTrue(capped.omitted)
        assertEquals(WRITING_FILE_LIMIT, capped.files.size)
    }

    @Test fun `scoped reads recover path-only generated media and named writes even with asset index disabled`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            for (disabled in listOf(false, true)) {
                server.history("diskOutputs") { if (disabled) it.replace("note.txt", "note.zip") else it }
                if (disabled) server.enqueue(MockResponse.Builder().code(503).build()) else server.reply("pathAssets")
                for (bytes in listOf("png", "mp4", "x,y", "note")) server.enqueue(MockResponse.Builder().body(bytes).build())
                val answer = client.answerWithFiles(writer, request)!!
                val note = if (disabled) "note.zip" else "note.txt"
                assertFalse(answer.omitted)
                assertEquals(listOf("chart.png", "test clip.mp4", "data set.csv", note), answer.files.map { it.name })
                assertEquals(listOf("image/png", "video/mp4", "text/csv", if (disabled) "application/zip" else "text/plain"),
                    answer.files.map { it.mime })
                assertEquals("/api/session/ses_${request.id}", server.takeRequest().url.encodedPath)
                assertEquals("/api/session/ses_${request.id}/message", server.takeRequest().url.encodedPath)
                assertEquals("generated", server.takeRequest().url.queryParameter("source"))
                for (path in listOf("chart.png", "media/test%20clip.mp4", "reports/data%20set.csv", note)) {
                    val get = server.takeRequest()
                    assertEquals("GET", get.method)
                    assertEquals(Credentials.basic("opencode", writer.token), get.headers["Authorization"])
                    assertEquals("/api/fs/read/$path", get.url.encodedPath)
                    assertEquals(1, get.url.querySize)
                    assertEquals(root, get.url.queryParameter("location[directory]"))
                }
            }
            assertEquals(14, server.requestCount)
        }
    }

    @Test fun `untrusted paths tool inputs links and incomplete notices cannot select files`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            val invalid = listOf("$root-copy", "$root/..", "$root/.keys", "$root/%2e%2e", "$root//remote", "$root/..%2f",
                "$root/\\\\machine", "$root/\\n", "remote:$root", "//$root", "https://example.org", "/etc")
            for (unsafe in invalid) {
                server.history("diskOutputs") { it.replace(root, unsafe) }
                val answer = client.answerWithFiles(writer, request)!!
                assertTrue(answer.files.isEmpty())
                assertTrue(answer.omitted)
            }
            server.history("diskOutputs") { it.replace("\"write\"", "\"read\"").replace("\"state\":\"completed\"", "\"state\":\"running\"") }
            assertTrue(client.answerWithFiles(writer, request)!!.files.isEmpty())
            server.history("diskOutputs") { it.replace("\"type\":\"synthetic\"", "\"type\":\"location-switched\"") }
            assertTrue(client.answerWithFiles(writer, request)!!.files.isEmpty())
            assertEquals(2 * (invalid.size + 2), server.requestCount)
        }
    }

    @Test fun `scoped reads reject mismatched local assets redirects and excess bytes without dropping text`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.history("diskOutputs") { it.replace("\"name\":\"write\"", "\"name\":\"read\"") }
            server.reply("pathAssets") { it.replaceFirst("\"environmentID\":\"local\"", "\"environmentID\":\"remote\"") }
            server.enqueue(MockResponse.Builder().chunkedBody("longer than indexed", 2).build())
            val client = server.client()
            val media = client.answerWithFiles(writer, request)!!
            assertTrue(media.omitted && media.files.isEmpty())
            assertTrue(media.text.startsWith("Here are"))
            assertEquals(4, server.requestCount)
            repeat(3) { server.takeRequest() }
            assertEquals("/api/fs/read/media/test%20clip.mp4", server.takeRequest().url.encodedPath)

            server.history("diskOutputs") { it.replace("\"synthetic\"", "\"system\"")
                .replace("$root/reports/data set.csv", "reports/data set.csv") }
            server.enqueue(MockResponse.Builder().body("x,y").build())
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://example.org/note.txt").build())
            val docs = client.answerWithFiles(writer, request)!!
            assertTrue(docs.omitted)
            assertEquals("data set.csv", docs.files.single().name)
            assertEquals(8, server.requestCount)
        }
    }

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
                assertTrue(runCatching { client.pair(bad, workspace) }.isFailure)
            }
            assertEquals(origin, OpenCode.pairingOrigin(qr))
            assertEquals(0, server.requestCount)
            server.reply("pair")
            assertEquals(origin, client.pair(qr, workspace).origin)
            val scan = server.takeRequest()
            assertEquals(path, scan.url.encodedPath)
            assertNull(scan.headers["Authorization"])
            server.enqueue(MockResponse.Builder().code(401).build())
            val error = runCatching { client.pair(origin + path, workspace) }.exceptionOrNull()
            assertEquals(WritingIssue.PairRejected, (error as PairingFailure).issue)
            assertEquals(path, server.takeRequest().url.encodedPath)
        }
    }

    @Test fun `network and certificate errors have distinct pairing guidance`() = runBlocking {
        for ((failure, issue) in listOf(java.net.UnknownHostException() to WritingIssue.PairNetwork,
                javax.net.ssl.SSLHandshakeException("test") to WritingIssue.PairTls)) {
            val client = OpenCode(OkHttpClient.Builder().addInterceptor { throw failure })
            val error = runCatching { client.pair(link, workspace) }.exceptionOrNull()
            assertEquals(issue, (error as PairingFailure).issue)
        }
    }

    @Test fun `pair and hand off without chat data then follow cursors to final text only`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client()
            server.reply("pair")
            val connection = client.pair(link, workspace)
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
                assertEquals(root, location.url.queryParameter("location[directory]"))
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
            server.history("running")
            assertNull(client.answer(connection, request))
            assertEquals("/api/session/ses_${request.id}", server.takeRequest().url.encodedPath)
            val poll = server.takeRequest()
            assertEquals("/api/session/ses_${request.id}/message", poll.url.encodedPath)
            assertEquals(auth, poll.headers["Authorization"])
            server.history("running") { it.replace("\"cursor\":{}", "\"cursor\":{\"next\":\"a+b&c\"}") }
            server.reply("completed")
            assertEquals("Received, thanks!", client.answer(connection, request))
            assertEquals("/api/session/ses_${request.id}", server.takeRequest().url.encodedPath)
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
            val connection = writer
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
            server.reply("location") { it.replace(root, "/home/sample") }
            rejected("location")
            server.reply("location")
            server.enqueue(MockResponse.Builder().code(400).build())
            rejected("location", "session")
            val valid = fixtures.getValue("created").jsonObject.getValue("data").jsonObject
            for (bad in listOf(valid - "id", valid + ("id" to JsonPrimitive("ses_other")), valid - "location",
                valid + ("location" to JsonNull), valid + ("location" to buildJsonObject {}), valid - "permissions",
                valid + ("permissions" to JsonArray(emptyList()))) +
                listOf("/home/sample", "/home/other/zulip-opencode", "$root-2", "$root/..", "zulip-opencode").map { path ->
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
        for (path in listOf("reply.md", "folder/sub/file", "$root/folder/file", "..notes"))
            assertEquals(path, "allow", effect("edit", path))
        for (path in listOf("..", "../file", "..\\file", "folder/..", "folder/../../file", "$root/../file",
            "/home/sample/other", "/home/other/zulip-opencode/file", "$root-copy/file", "/tmp/outside")) {
            assertEquals(path, "deny", effect("edit", path))
            assertEquals(path, "allow", effect("read", path))
        }
        for (action in listOf("shell", "external_directory", "execute", "browser_open", "subagent", "read"))
            assertEquals("allow", effect(action, "*"))
        val base = Files.createTempDirectory("zurill-writer")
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
                assertTrue(runCatching { client.pair(bad, workspace) }.isFailure)
            }
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", link).build())
            server.reply("pair")
            assertTrue(runCatching { client.pair(link, workspace) }.isFailure)
            assertEquals(1, server.requestCount)
            val connection = client.pair(link, workspace)
            server.history("running") { it.replace("msg_${request.id}", "msg_other") }
            assertTrue(runCatching { client.answer(connection, request) }.exceptionOrNull() is GenerationFailed)
            server.history("running") { it.replace("\"cursor\":{}", "\"cursor\":{\"next\":\"more\"}") }
            server.reply("completed") { it.replace("succeeded", "interrupted") }
            assertTrue(runCatching { client.answer(connection, request) }.exceptionOrNull() is GenerationFailed)
        }
    }
}
