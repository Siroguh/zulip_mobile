package chat.zurill.server

import chat.zurill.core.ChatFailure
import chat.zurill.core.OrganizationProfile
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LoginOrganizationTest {
    private val profile = javaClass.getResource("/server-settings-profile.json")!!.readText()
    private val origin = "https://team.example.org:8443"
    private val path = "/user_avatars/12/realm/icon.png?version=3"

    private fun MockWebServer.client() = Zulip(OkHttpClient.Builder().cookieJar(object : CookieJar {
        override fun loadForRequest(url: HttpUrl) = listOf(Cookie.Builder().domain(url.host).name("session").value("synthetic").build())
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) = Unit
    }).addInterceptor { chain ->
        val request = chain.request()
        val target = request.url.toString()
        check(target == "$origin/api/v1/server_settings" || target == origin + path)
        chain.proceed(request.newBuilder().url(url(target.removePrefix(origin))).build())
    }.build())

    @Test fun `only an explicit icon load contacts the entered origin and neither request uses cookies or auth`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            for (url in listOf(path, origin + path)) {
                server.enqueue(MockResponse.Builder().body(profile.replace(path, url)).build())
                val org = zulip.discover(origin)
                assertEquals(origin, org.origin)
                assertEquals("Northstar", org.name)
                assertEquals("Design & research. Visit our guide.", org.description)
                assertTrue(org.password && org.requiresEmail && org.hasIcon)
                server.enqueue(MockResponse.Builder().addHeader("Content-Type", "image/png").body("png").build())
                assertEquals("png", zulip.loginIcon(org)?.decodeToString())
                for (expected in listOf("/api/v1/server_settings", path)) {
                    val request = server.takeRequest()
                    assertEquals("GET", request.method)
                    assertEquals(server.url(expected), request.url)
                    for (header in listOf("Authorization", "Cookie", "Referer")) assertNull(request.headers[header])
                }
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun `reject external hosts canonical aliases and ambiguous paths before making an icon request`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            val unsafe = listOf("https://office.example.org$path", "https://team.example.org$path", "http://team.example.org:8443$path",
                "//team.example.org:8443$path", "https://user@team.example.org:8443$path", "$origin@elsewhere.example.org$path",
                "https://secure.gravatar.com/avatar/123", "/api/v1/users/me", "/private/..$path", "/%2e%2e$path",
                "$path&tracking=id", "$path#extra", "$path\\n", "/user_avatars/12/realm%2ficon.png", "data:image/png;base64,abc")
            for (url in unsafe) {
                server.enqueue(MockResponse.Builder().body(profile.replace(path, url)).build())
                val org = zulip.discover(origin)
                assertFalse(org.hasIcon)
                assertNull(zulip.loginIcon(org))
                assertNotNull(org.description)
            }
            assertEquals(unsafe.size, server.requestCount)
        }
    }

    @Test fun `malformed and missing fields and manual login do not reuse an earlier profile`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            server.enqueue(MockResponse.Builder().body(profile).build())
            val first = zulip.discover(origin)
            assertTrue(first.hasIcon)
            assertNotNull(first.description)
            for (extra in listOf("", """ "realm_icon":null, "realm_description":null,""",
                """ "realm_icon":{}, "realm_description":42,""", """ "realm_description":"<p> </p>",""")) {
                val body = """{$extra "zulip_version":"9.0","realm_uri":"$origin","email_auth_enabled":true}"""
                server.enqueue(MockResponse.Builder().body(body).build())
                val org = zulip.discover(origin)
                assertNull(org.name)
                assertNull(org.description)
                assertNull(zulip.loginIcon(org))
                assertTrue(org.password)
            }
            assertNull(zulip.loginIcon(LoginServer.manual(origin)))
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun `login text drops hidden content and directional controls and bounds HTML and Unicode output`() {
        assertEquals("One two", OrganizationProfile.loginName("One\u202etwo"))
        val html = "<style>secret</style><p>One&#x202e;two</p><div hidden>hidden</div>" +
            "<script>alert(1)</script><div class='spoiler-content'>secret</div><iframe>frame</iframe>"
        assertEquals("One two", OrganizationProfile.loginDescription(html))
        assertEquals("🌱".repeat(999) + "…", OrganizationProfile.loginDescription("🌱".repeat(1001)))
        assertNull(OrganizationProfile.loginDescription("x".repeat(16 * 1024 + 1)))
    }

    @Test fun `icons reject redirects wrong types partial responses and oversized streamed bodies`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            server.enqueue(MockResponse.Builder().body(profile).build())
            val org = zulip.discover(origin)
            val large = "x".repeat(512 * 1024 + 1)
            val responses = listOf(
                MockResponse.Builder().code(302).addHeader("Location", "https://other.example.org$path"),
                MockResponse.Builder().code(307).addHeader("Location", "/api/v1/users/me"),
                MockResponse.Builder().code(206).addHeader("Content-Type", "image/png").body("partial"),
                MockResponse.Builder().addHeader("Content-Type", "image/svg+xml").body("svg"),
                MockResponse.Builder().addHeader("Content-Type", "image/png").body(large),
                MockResponse.Builder().addHeader("Content-Type", "image/png").chunkedBody(large, 8192),
            )
            for (response in responses) {
                server.enqueue(response.build())
                assertTrue(runCatching { zulip.loginIcon(org) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(1 + responses.size, server.requestCount)
        }
    }
}
