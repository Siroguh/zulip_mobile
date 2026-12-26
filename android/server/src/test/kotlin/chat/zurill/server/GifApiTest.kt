package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test

class GifApiTest {
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private val account = Account.create("office.example.org", "alex@example.org", "test-key")
    private fun MockWebServer.reply(text: String) = enqueue(MockResponse.Builder().body(text).build())

    @Test fun `live registration and rating changes never enable provider searches even with valid keys`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val endpoint = server.url("/")
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.host == "office.example.org")
                val local = request.url.newBuilder().scheme(endpoint.scheme).host(endpoint.host).port(endpoint.port).build()
                chain.proceed(request.newBuilder().url(local).build())
            }.build()
            server.reply(fixture("profile"))
            val client = Zulip(http).connect(account)
            server.takeRequest()
            val queue = json.parseToJsonElement(fixture("gif-queue")).jsonObject
            val providers = listOf("tenor", "klipy", "giphy")
            for (provider in providers) {
                val registration = JsonObject(queue.filterKeys { !it.endsWith("_api_key") || it == "${provider}_api_key" })
                val key = registration.getValue("${provider}_api_key").jsonPrimitive.content
                assertTrue(key.isNotBlank())
                assertEquals(GifRating.G, registration.gifPolicy(530)?.current)
                server.reply(registration.toString())
                server.reply(fixture("gif-events"))
                server.reply(fixture("gif-events").replace("\"id\": 0", "\"id\": 1").replace("\"value\": 0", "\"value\": 2"))
                server.reply("""{"events":[{"id":2,"type":"realm","op":"update_dict","data":{"gif_rating_policy":1}}]}""")
                server.reply("{}")
                val before = server.requestCount
                val changes = withTimeout(5_000) { client.changes().take(4).toList() }
                assertTrue(Change.Registered in changes.first())
                assertTrue(changes.drop(1).all { Change.GifSettings in it })
                assertTrue(changes.flatten().none { it is Change.Gifs })
                assertEquals(5, server.requestCount - before)
                val requests = List(5) { server.takeRequest() }
                assertEquals(listOf("POST", "GET", "GET", "GET", "DELETE"), requests.map { it.method })
                val fields = requests.first().body!!.utf8().substringAfter("fetch_event_types=").substringBefore('&')
                assertTrue("%22realm%22" in fields)
                for (field in providers) assertFalse(field in fields)
                for (request in requests) {
                    assertFalse(key in request.url.toString())
                    assertFalse(request.headers.any { key in it.second })
                    assertFalse(key in request.body?.utf8().orEmpty())
                }
            }
        }
    }

    @Test fun `anonymous provider requests encode filters and pagination and reject redirects and oversized responses`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val requests = mutableListOf<HttpUrl>()
            val http = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                check(request.url.isHttps && request.headers.size == 0)
                requests.add(request.url)
                chain.proceed(request.newBuilder().url(server.url(request.url.encodedPath)).build())
            }.build()
            val api = Api(http, account.origin, account)
            fun source(level: Int, rating: GifRating?, tenor: String? = "t", klipy: String? = "k", giphy: String? = "g") =
                api.syntheticGifSource(level, rating, tenor, klipy, giphy)
            assertNull(source(530, null)); assertNull(source(530, GifRating.Disabled)); assertNull(source(54, GifRating.G))
            assertNull(source(485, GifRating.G, "", "k", ""))
            assertEquals(GifProvider.Giphy, source(441, GifRating.G)?.provider)
            for ((rating, filter) in listOf(GifRating.G to "high", GifRating.PG to "medium", GifRating.PG13 to "low", GifRating.R to "off")) {
                val tenor = source(442, rating)!!
                server.reply(fixture("gif-results"))
                val result = tenor.search("", "es", null)
                assertEquals("https://tenor.googleapis.com/v2/featured", requests.last().toString().substringBefore('?'))
                assertEquals(filter, requests.last().queryParameter("contentfilter"))
                assertEquals("ZurillAndroid", requests.last().queryParameter("client_key"))
                assertEquals("next+page/2=", result.next)
                val item = result.items.single()
                assertEquals("A waving hand", item.title)
                assertTrue(item.link.endsWith("wave.gif"))
                server.reply("GIF89a")
                assertEquals("GIF89a", tenor.preview(item).decodeToString())
                assertEquals("https://media.tenor.com/example/small.gif", requests.last().toString())
            }
            val klipy = source(486, GifRating.PG, "")!!
            server.reply(fixture("gif-results").replace("media.tenor.com", "static.klipy.com"))
            klipy.search("hi & bye", "en_GB", "next+page/2=")
            val search = requests.last()
            assertEquals("api.klipy.com", search.host)
            assertEquals("/v2/search", search.encodedPath)
            assertEquals("hi & bye", search.queryParameter("q"))
            assertEquals("en_GB", search.queryParameter("locale"))
            assertEquals("next+page/2=", search.queryParameter("pos"))
            assertNull(search.queryParameter("client_key"))
            val giphy = source(55, GifRating.PG13)!!
            server.reply(fixture("giphy-results"))
            val result = giphy.search("", "de", null)
            assertEquals("1", result.next)
            assertEquals("/v1/gifs/trending", requests.last().encodedPath)
            assertEquals("pg-13", requests.last().queryParameter("rating"))
            assertTrue(result.items.single().link.contains("giphy.gif?"))
            server.reply(fixture("giphy-results").replace("\"offset\": 0", "\"offset\": 1"))
            assertNull(giphy.search("yes", "de", result.next).next)
            assertEquals("1", requests.last().queryParameter("offset"))
            assertEquals("de", requests.last().queryParameter("lang"))
            val link = result.items.single().link
            val image = LinkedGif.from(InlineImage(link, link, null), "office.example.org")!!
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://example.org/other.gif").build())
            assertTrue(runCatching { DownloadApi(api).linkedGif(image) }.exceptionOrNull() is ChatFailure)
            assertEquals(link, requests.last().toString())
            server.reply("x".repeat(2 * 1024 * 1024 + 1))
            assertTrue(runCatching { giphy.preview(result.items.single()) }.exceptionOrNull() is ChatFailure)
            val path = "/external_content/" + "a".repeat(40) + "/" + link.encodeToByteArray().toHexString()
            val proxied = LinkedGif.from(InlineImage(link, path, null), "office.example.org")!!
            server.reply("GIF89a")
            assertEquals("GIF89a", DownloadApi(api).linkedGif(proxied).decodeToString())
            assertEquals(account.origin + path, requests.last().toString())
            assertEquals(14, server.requestCount)
        }
    }

    @Test fun `demo results use local animated files and leave personal uploads alone`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val source = client.changes().first().filterIsInstance<Change.Gifs>().single().source!!
        val previous = client.files()
        val page = source.search("", "en", null)
        val items = page.items + source.search("", "en", page.next).items
        assertEquals(8, items.size)
        for (item in items) assertTrue(source.preview(item).decodeToString(0, 6).startsWith("GIF8"))
        val hello = source.search("HELLO", "en", null).items.single()
        assertTrue(client.render("[](${hello.link})").contains("data-original-src=\"${hello.link}\""))
        assertEquals(previous, client.files())
        client.setGifRating(client.organizationDefaults().gifs!!, GifRating.Disabled, 530)
        assertNull(client.changes().first().filterIsInstance<Change.Gifs>().single().source)
    }
}
