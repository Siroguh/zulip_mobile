package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.*
import org.junit.Assert.*
import org.junit.Test

class SpectatorApiTest {
    private val origin = "https://demo.example.org"
    private val csrf = "a".repeat(32)
    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readText()
    private val data = json.parseToJsonElement(fixture("spectator.json")).jsonObject
    private fun sample(key: String) = data.getValue(key).toString()
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.client() = Zulip(OkHttpClient.Builder().cookieJar(object : CookieJar {
        override fun loadForRequest(url: HttpUrl): List<Cookie> = error("Unexpected session cookie lookup")
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = error("Unexpected cookie storage")
    }).addInterceptor { chain ->
        val request = chain.request()
        check(request.url.isHttps && request.url.host == "demo.example.org" && request.url.port == 443)
        check(request.header("Authorization") == null)
        val target = url(request.url.encodedPath).newBuilder().encodedQuery(request.url.encodedQuery).build()
        chain.proceed(request.newBuilder().url(target).build())
    }.build())

    @Test fun `only explicit supported same origin discovery enables spectator access`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            assertNull(LoginServer.manual(origin).spectator)
            val settings = sample("settings")
            for (invalid in listOf(settings.replace("true", "false"), settings.replace("true", "\"true\""),
                    settings.replace("realm_web_public_access_enabled", "other"), settings.replace("480", "154"),
                    settings.replace("realm_url", "other"), settings.replace("success", "error"),
                    settings.replace(origin, "$origin:8443"), settings.replace(origin, "$origin/a/.."),
                    settings.replace(origin, "http://demo.example.org"), settings.replace(origin, "https://example.org"),
                    settings.replace(origin, "https://user@demo.example.org"))) {
                server.reply(invalid)
                assertNull(zulip.discover(origin).spectator)
            }
            server.reply(settings)
            assertNull(zulip.discover("$origin/path/..").spectator)
            server.reply(settings.replace("480", "155").replace("realm_url", "realm_uri"))
            assertNotNull(zulip.discover(origin).spectator)
        }
    }

    @Test fun `anonymous channel snapshot sends only fresh CSRF and all pages narrow to web public and exact topic`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(sample("settings"))
            server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", "__Host-sessionid=ignored; Secure; Path=/")
                .addHeader("Set-Cookie", "__Host-csrftoken=$csrf; Secure; HttpOnly; Path=/").build())
            server.reply(sample("register"))
            server.reply(sample("topics"))
            server.reply(sample("messages"))
            server.reply(sample("messages").replace("102", "99"))
            val visitor = requireNotNull(server.client().discover(origin).spectator)
            val channels = visitor.channels()
            assertEquals(listOf(20L, 30L, 60L), channels.map { it.id })
            val topic = visitor.topics(channels.last()).single()
            assertEquals(Topic("", 102), topic)
            val thread = Conversation.Thread(channels.last(), topic.name)
            val row = visitor.messages(thread, null).messages.single()
            assertTrue((row.body.blocks.single() as Block.Paragraph).spans.any { it.bold })
            assertEquals(99L, visitor.messages(thread, row.id).messages.single().id)
            assertEquals("/api/v1/server_settings", server.takeRequest().url.encodedPath)
            val home = server.takeRequest()
            assertEquals("HEAD", home.method)
            assertEquals("/", home.url.encodedPath)
            assertNull(home.headers["Cookie"])
            val register = server.takeRequest()
            assertEquals("POST", register.method)
            assertEquals("/json/register", register.url.encodedPath)
            assertEquals("__Host-csrftoken=$csrf", register.headers["Cookie"])
            assertEquals(csrf, register.headers["X-CSRFToken"])
            assertEquals(origin, register.headers["Origin"])
            assertEquals("event_types=%5B%22subscription%22%5D&client_gravatar=false&include_subscribers=false", register.body!!.utf8())
            val topics = server.takeRequest()
            assertEquals("/json/users/me/60/topics", topics.url.encodedPath)
            assertEquals("true", topics.url.queryParameter("allow_empty_topic_name"))
            assertNull(topics.headers["Cookie"])
            for (anchor in listOf("newest", "102")) {
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/json/messages", request.url.encodedPath)
                assertNull(request.headers["Cookie"])
                assertNull(request.headers["X-CSRFToken"])
                assertEquals(anchor, request.url.queryParameter("anchor"))
                assertEquals((anchor == "newest").toString(), request.url.queryParameter("include_anchor"))
                assertEquals("true", request.url.queryParameter("allow_empty_topic_name"))
                assertEquals("true", request.url.queryParameter("apply_markdown"))
                assertEquals("""[{"operator":"channels","operand":"web-public"},{"operator":"channel","operand":60},{"operator":"topic","operand":""}]""",
                    request.url.queryParameter("narrow"))
            }
        }
    }

    @Test fun `legacy narrows keep the exact topic and omit newer options`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(sample("settings").replace("480", "249"))
            val visitor = requireNotNull(server.client().discover(origin).spectator)
            server.reply(sample("messages").replace("\"subject\":\"\"", "\"subject\":\"B & C\""))
            visitor.messages(Conversation.Thread(Channel(60, "support"), "B & C"), null)
            server.takeRequest()
            val url = server.takeRequest().url
            assertNull(url.queryParameter("allow_empty_topic_name"))
            assertEquals("""[{"operator":"streams","operand":"web-public"},{"operator":"stream","operand":60},{"operator":"topic","operand":"B & C"}]""",
                url.queryParameter("narrow"))
        }
    }

    @Test fun `fail closed on redirects missing CSRF and broader or unrendered message results`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(sample("settings"))
            val visitor = requireNotNull(server.client().discover(origin).spectator)
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "https://example.org/").build())
            assertTrue(runCatching { visitor.channels() }.exceptionOrNull() is ChatFailure)
            val unusable = listOf("sessionid=$csrf; Secure; Path=/", "csrftoken=$csrf; Path=/",
                "csrftoken=$csrf; Secure; Path=/; Domain=example.org", "csrftoken=$csrf; Secure; Path=/; Max-Age=0")
            for (cookie in unusable) {
                server.enqueue(MockResponse.Builder().addHeader("Set-Cookie", cookie).build())
                assertTrue(runCatching { visitor.channels() }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(2 + unusable.size, server.requestCount)
            val thread = Conversation.Thread(Channel(60, "support"), "")
            val valid = sample("messages")
            for (bad in listOf(valid.replace("\"stream\"", "\"private\""), valid.replace("\"stream_id\":60", "\"stream_id\":61"),
                    valid.replace("\"subject\"", "\"absent\""), valid.replace("\"subject\":\"\"", "\"subject\":\"other\""),
                    valid.replace("text/html", "text/x-markdown"), valid.replace("support", "renamed"),
                    valid.replace("\"found_oldest\"", "\"ignored_parameters_unsupported\":[\"narrow\"],\"found_oldest\""))) {
                server.reply(bad)
                assertTrue(runCatching { visitor.messages(thread, null) }.exceptionOrNull() is ChatFailure)
            }
        }
    }

    @Test fun `reject signed snapshots and remove ordinary private archived or protected channels`() {
        val snapshot = sample("register")
        fun channels(text: String) = spectatorChannels(json.parseToJsonElement(text).jsonObject, 480)
        assertThrows(ChatFailure::class.java) { channels(snapshot.replace("null", "\"signed-in\"")) }
        assertThrows(ChatFailure::class.java) { channels(snapshot.replace("480", "154")) }
        assertThrows(ChatFailure::class.java) { channels(snapshot.replace("\"queue_id\"", "\"user_id\":42,\"queue_id\"")) }
        for (invalid in listOf(snapshot.replace("is_web_public", "missing"), snapshot.replace("\"is_web_public\":true", "\"is_web_public\":false"),
                snapshot.replace("\"invite_only\":false", "\"invite_only\":true"), snapshot.replace("history_public_to_subscribers", "missing"),
                snapshot.replace("is_archived", "missing"))) assertTrue(channels(invalid).isEmpty())
    }

    @Test fun `demo has separate public history with two pages and never opens a non public channel`() = runBlocking {
        val visitor = DemoSpectator(::fixture)
        val design = visitor.channels().single { it.id == 20L }
        val thread = Conversation.Thread(design, "Inbox layout")
        val latest = visitor.messages(thread, null)
        assertFalse(latest.oldest)
        assertEquals(listOf(111L, 113L), latest.messages.map { it.id })
        assertEquals(listOf(108L, 109L), visitor.messages(thread, 111).messages.map { it.id })
        assertTrue(runCatching { visitor.topics(Channel(10, "general")) }.exceptionOrNull() is ChatFailure)
    }
}
