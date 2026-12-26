package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class TusUploadTest {
    private val path = "/api/v1/tus/1/ab/example/notes.txt+multipart"
    private val finished = javaClass.getResource("/tus-finished.json")!!.readText()
    private var bytes = "abcdefghij"
    private val file = Upload("Notes.txt", "text/plain", 10) { bytes.byteInputStream() }

    private fun MockWebServer.api(): Api {
        start()
        return Api(OkHttpClient.Builder().followRedirects(false).retryOnConnectionFailure(false).build(),
            url("/").toString().dropLast(1), Account.create("office.example.org", "alex@example.org", "test-key"))
            .apply { featureLevel = 296 }
    }

    private fun MockWebServer.reply(code: Int, offset: Int? = null, location: String? = null, body: String? = null, length: Int = 10) {
        val builder = MockResponse.Builder().code(code).addHeader("Tus-Resumable", "1.0.0")
        if (offset != null) builder.addHeader("Upload-Offset", "$offset").addHeader("Upload-Length", "$length")
        if (location != null) builder.addHeader("Location", location)
        if (body != null) builder.body(body)
        if (code == 503) builder.addHeader("Retry-After", "0")
        enqueue(builder.build())
    }

    private suspend fun UploadTransfer.failure(progress: suspend (UploadTransfer) -> Unit = {}) =
        (runCatching { transfer(progress) }.exceptionOrNull() as ChatFailure).problem

    @Test fun `only large known files on supported servers use resumable uploads and current limits apply`() = runBlocking {
        MockWebServer().use { server ->
            val api = server.api()
            val client = ComposerApi(api)
            val large = Upload("big", null, 25L * 1024 * 1024) { error("should not open") }
            assertNull(client.resumable(file))
            assertNull(client.resumable(Upload("unknown", null, null) { error("unexpected") }))
            api.featureLevel = 295
            assertNull(client.resumable(large))
            api.featureLevel = 296
            val transfer = requireNotNull(client.resumable(large))
            api.uploadLimitMiB = 24
            assertEquals(Problem.UploadSize, transfer.failure())
            assertEquals(0, server.requestCount)
        }
    }

    @Test fun `resume a partially accepted chunk from HEAD without replaying POST or completed bytes`() = runBlocking {
        MockWebServer().use { server ->
            val transfer = TusUpload(server.api(), file, 4)
            server.reply(201, location = server.url(path).toString())
            server.reply(204, 4)
            server.reply(503)
            server.reply(200, 6)
            server.reply(204, 8)
            server.reply(200, 10, body = finished)
            lateinit var checkpoint: UploadTransfer
            assertEquals(Problem.Server, transfer.failure { checkpoint = it })
            assertEquals(3, server.requestCount)
            assertEquals(4L, checkpoint.confirmed)
            val offsets = mutableListOf<Long>()
            val link = checkpoint.transfer { offsets.add(it.confirmed) }
            assertEquals(listOf(6L, 8L), offsets.distinct())
            assertEquals(Attachment("Notes.txt", "/user_uploads/1/ab/example/notes.txt"), link)
            val calls = List(6) { server.takeRequest() }
            assertEquals(listOf("POST", "PATCH", "PATCH", "HEAD", "PATCH", "PATCH"), calls.map { it.method })
            assertTrue(calls.all { it.headers["Tus-Resumable"] == "1.0.0" && it.headers["Authorization"]!!.startsWith("Basic ") })
            assertEquals("/api/v1/tus/", calls.first().url.encodedPath)
            assertEquals("10", calls.first().headers["Upload-Length"])
            assertEquals("filename Tm90ZXMudHh0,filetype dGV4dC9wbGFpbg==", calls.first().headers["Upload-Metadata"])
            assertTrue(calls.drop(1).all { it.url.encodedPath == path })
            val writes = calls.filter { it.method == "PATCH" }
            assertTrue(writes.all { it.headers["Content-Type"] == "application/offset+octet-stream" })
            assertEquals(listOf("0", "4", "6", "8"), writes.map { it.headers["Upload-Offset"] })
            assertEquals(listOf("abcd", "efgh", "gh", "ij"), writes.map { it.body?.utf8() })
        }
    }

    @Test fun `never send credentials or file bytes to a different origin or a non-tus API route`() = runBlocking {
        MockWebServer().use { server ->
            val transfer = TusUpload(server.api(), file, 4)
            val locations = listOf("https://other.invalid$path", "//other.invalid$path", "/api/v1/messages/10",
                "/api/v1/tus/../messages", "$path?token=other", "$path#fragment", "/api/v1/tus/%2e%2e%2fother")
            for (url in locations) {
                server.reply(201, location = url)
                assertEquals(Problem.Server, transfer.failure())
            }
            assertEquals(locations.size, server.requestCount)
        }
    }

    @Test fun `changed content including a partial block or a false length cannot splice different documents`() = runBlocking {
        MockWebServer().use { server ->
            val transfer = TusUpload(server.api(), file, 4)
            server.reply(201, location = path)
            server.reply(204, 4)
            server.reply(503)
            lateinit var checkpoint: UploadTransfer
            assertEquals(Problem.Server, transfer.failure { checkpoint = it })
            for (value in listOf("Xbcdefghij", "abcdeXghij", "short")) {
                bytes = value
                server.reply(200, 6)
                assertEquals(Problem.UploadAccess, checkpoint.failure())
            }
            bytes = "abcdefghijk"
            server.reply(200, 8)
            assertEquals(Problem.UploadAccess, checkpoint.failure())
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun `resume rejects a different length or progress outside the last write and never follows redirects`() = runBlocking {
        MockWebServer().use { server ->
            val transfer = TusUpload(server.api(), file, 4)
            server.reply(201, location = path)
            server.reply(204, 4)
            server.reply(204, 9)
            lateinit var checkpoint: UploadTransfer
            assertEquals(Problem.Server, transfer.failure { checkpoint = it })
            server.reply(200, 3)
            server.reply(200, 9)
            server.reply(200, 6, length = 11)
            repeat(3) { assertEquals(Problem.UploadLost, checkpoint.failure()) }
            server.reply(307, location = "/api/v1/messages")
            server.reply(413)
            assertEquals(Problem.Server, checkpoint.failure())
            assertEquals(Problem.UploadSize, transfer.failure())
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun `lost final response and expired session require a new decision and never invent a link`() = runBlocking {
        MockWebServer().use { server ->
            val transfer = TusUpload(server.api(), file, 10)
            server.reply(201, location = path)
            server.reply(200, 10, body = finished.replace("/user_uploads/", "https://other.invalid/user_uploads/"))
            lateinit var checkpoint: UploadTransfer
            assertEquals(Problem.Server, transfer.failure { checkpoint = it })
            server.reply(200, 10)
            assertEquals(Problem.UploadLost, checkpoint.failure())
            server.reply(410)
            assertEquals(Problem.UploadLost, checkpoint.failure())
            assertEquals(4, server.requestCount)
        }
    }
}
