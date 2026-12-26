package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class LinkedMediaApiTest {
    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readText()
    private val account = Account.create("office.example.org", "alex@example.org", "test-key")
    private val organization = account.origin.removePrefix("https://")

    @Test fun `demo linked image and embedded video use local samples and retain the original links`() = runBlocking {
        val demo = DemoClient(load = ::fixture)
        val message = demo.messages(Feed.Recent).messages.first { it.id == 111L }
        val image = message.body.blocks.filterIsInstance<Block.ImagePreview>().single().image
        val card = message.body.blocks.filterIsInstance<Block.LinkPreview>().single()
        val media = listOf(LinkedMedia.from(image, demo.organization)!!, LinkedMedia.from(card, demo.organization)!!)
        assertEquals(listOf(LinkedMedia.Kind.Image, LinkedMedia.Kind.VideoThumbnail), media.map { it.kind })
        for (item in media) {
            assertTrue(demo.linkedMedia(item).size in 1..LinkedMedia.BYTE_LIMIT)
            assertTrue(item.href in demo.source(111))
        }
        assertFalse(message.preview.contains("external_content"))
        assertTrue(message.body.images(demo.organization).isEmpty())
        assertTrue(message.copy(previewsHidden = true).body.blocks.none { it is Block.LinkPreview })
    }

    @Test fun `only the bound proxy receives anonymous bounded requests and no redirect is followed`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.toString() == account.origin + request.url.encodedPath)
                check(chain.readTimeoutMillis() == 60_000)
                check(chain.call().timeout().timeoutNanos() == TimeUnit.MINUTES.toNanos(1))
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            val client = DownloadApi(Api(http, account.origin, account))
            val href = "https://media.example.org/spacing.png"
            val path = "/external_content/" + "a".repeat(40) + "/" + href.encodeToByteArray().toHexString()
            val image = InlineImage(href, path, null)
            val media = LinkedMedia.from(image, organization)!!
            val other = LinkedMedia.from(image, "other.example.org")!!
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body("png").build())
            assertTrue(runCatching { client.linkedMedia(other) }.exceptionOrNull() is ChatFailure)
            assertEquals(0, server.requestCount)
            assertEquals("png", client.linkedMedia(media).decodeToString())
            val first = server.takeRequest()
            assertEquals(path, first.url.encodedPath)
            assertNull(first.headers["Authorization"])
            assertNull(first.headers["Cookie"])
            assertNull(first.headers["Referer"])
            assertNull(first.headers["Range"])
            assertEquals(8 * 1024 * 1024, LinkedMedia.BYTE_LIMIT)
            for (bad in listOf(
                MockResponse.Builder().code(302).addHeader("Location", "https://other.example.org/image.png"),
                MockResponse.Builder().code(307).addHeader("Location", "/user_uploads/1/private.png"),
                MockResponse.Builder().addHeader("Content-Type", "text/html").body("html"),
                MockResponse.Builder().addHeader("Content-Type", "image/svg+xml").body("svg"),
                MockResponse.Builder().addHeader("Content-Type", "image/jpeg").setHeader("Content-Length", LinkedMedia.BYTE_LIMIT + 1),
            )) {
                server.enqueue(bad.build())
                assertTrue(runCatching { client.linkedMedia(media) }.exceptionOrNull() is ChatFailure)
                assertEquals(path, server.takeRequest().url.encodedPath)
            }
            val video = "https://media.example.org/clip.mp4"
            val src = "/external_content/" + "b".repeat(40) + "/" + video.encodeToByteArray().toHexString()
            val frame = LinkedMedia.from(InlineImage(video, src, null, videoFrame = true), organization)!!
            server.enqueue(MockResponse.Builder().code(206).addHeader("Content-Type", "video/mp4").body("mp4").build())
            assertEquals("mp4", client.linkedMedia(frame).decodeToString())
            val last = server.takeRequest()
            assertEquals(src, last.url.encodedPath)
            assertEquals("bytes=0-${LinkedMedia.BYTE_LIMIT - 1}", last.headers["Range"])
            assertNull(last.headers["Authorization"])
            assertEquals(7, server.requestCount)
            // Exercise the same bounded reader with a small limit and no Content-Length.
            server.enqueue(MockResponse.Builder().chunkedBody("12345", 2).build())
            val request = Request.Builder().url(server.url("/chunked")).build()
            assertTrue(runCatching { OkHttpClient().publicBytes(request, 4) }.exceptionOrNull() is ChatFailure)
        }
    }
}
