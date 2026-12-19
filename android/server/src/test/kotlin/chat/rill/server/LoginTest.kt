package chat.rill.server

import chat.rill.core.ChatFailure
import chat.rill.core.Problem
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Credentials
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class LoginTest {
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.client() = Zulip(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        check(request.url.isHttps && request.url.host == "team.example.org")
        chain.proceed(request.newBuilder().url(url(request.url.encodedPath)).build())
    }.build())

    @Test fun `LDAP exchanges a password once and verifies the returned account on the entered origin`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("server-settings"))
            server.reply(fixture("login"))
            server.reply(fixture("profile"))
            val zulip = server.client()
            val org = zulip.discover("team.example.org/")
            assertEquals("Northstar", org.name)
            assertFalse(org.requiresEmail)
            assertTrue(org.password)
            val account = zulip.password(org, " alex ", " a&b+ ")
            assertEquals("https://team.example.org", account.origin)
            assertEquals(1L, zulip.connect(account).me.id)
            val settings = server.takeRequest()
            assertEquals("/api/v1/server_settings", settings.url.encodedPath)
            assertNull(settings.headers["Authorization"])
            val exchange = server.takeRequest()
            assertEquals("POST", exchange.method)
            assertEquals("/api/v1/fetch_api_key", exchange.url.encodedPath)
            assertNull(exchange.headers["Authorization"])
            assertNull(exchange.url.query)
            assertEquals("username=alex&password=+a%26b%2B+", exchange.body!!.utf8())
            val profile = server.takeRequest()
            assertEquals("/api/v1/users/me", profile.url.encodedPath)
            assertEquals(Credentials.basic("alex@example.org", "test-key"), profile.headers["Authorization"])
        }
    }

    @Test fun `discovery rejects a root domain and never posts unsupported credentials`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply("""{"zulip_version":"12.0"}""")
            server.reply("""{"zulip_version":"12.0","realm_name":"SSO","authentication_methods":{"password":false}}""")
            server.reply("""{"zulip_version":"12.0","realm_name":"Email","email_auth_enabled":true}""")
            val zulip = server.client()
            suspend fun discover() = zulip.discover("team.example.org")
            assertEquals(Problem.Address, (runCatching { discover() }.exceptionOrNull() as ChatFailure).problem)
            val sso = discover()
            assertFalse(sso.password)
            assertTrue(runCatching { zulip.password(sso, "alex@example.org", "test") }.exceptionOrNull() is ChatFailure)
            val email = discover()
            assertTrue(email.requiresEmail && email.password)
            assertTrue(runCatching { zulip.password(email, "alex", "test") }.exceptionOrNull() is ChatFailure)
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `refuses login redirects and reports rejected passwords without retrying`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("server-settings"))
            server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "https://team.example.org/other").build())
            server.enqueue(MockResponse.Builder().code(403).build())
            val zulip = server.client()
            val org = zulip.discover("team.example.org")
            for (problem in listOf(Problem.Server, Problem.Credentials)) {
                val failure = runCatching { zulip.password(org, "alex", "test") }.exceptionOrNull() as ChatFailure
                assertEquals(problem, failure.problem)
            }
            assertEquals(3, server.requestCount)
        }
    }
}
