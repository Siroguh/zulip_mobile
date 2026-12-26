package chat.zurill.server

import chat.zurill.core.ChatFailure
import chat.zurill.core.Problem
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Credentials
import okhttp3.HttpUrl.Companion.toHttpUrl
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

    @Test fun `SSO methods stay ordered on the entered origin and a callback produces a single verified login`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("server-settings-sso"))
            server.reply(fixture("profile"))
            val zulip = server.client()
            val org = zulip.discover("team.example.org")
            assertFalse(org.password)
            assertNull(org.resetPassword)
            assertEquals("https://team.example.org/register/", org.registration?.launchUrl())
            assertEquals(listOf("Team login", "GitHub"), org.providers.map { it.label })
            assertEquals(listOf("https://team.example.org/accounts/register/social/saml/team",
                "https://team.example.org/accounts/register/social/github"), org.providers.map { it.signup?.launchUrl() })
            val login = BrowserLogin(org, org.providers.first(), 100)
            val url = login.launchUrl().toHttpUrl()
            assertEquals("https://team.example.org/accounts/login/social/saml/team", url.newBuilder().query(null).build().toString())
            val otp = url.queryParameter("mobile_flow_otp")!!
            assertTrue(Regex("[0-9a-f]{64}").matches(otp))
            assertFalse(login.toString().contains(otp))
            BrowserLogin(org, org.providers.first(), 100).use { other -> assertFalse(other.launchUrl() == url.toString()) }
            val key = "SyntheticBrowserCredential000001"
            val bytes = otp.hexToByteArray()
            val encrypted = ByteArray(32) { (key[it].code xor bytes[it].toInt()).toByte() }.toHexString()
            val callback = "zulip://login?realm=https%3A%2F%2Fteam.example.org&email=alex%2Btest%40example.org&user_id=1&otp_encrypted_api_key=$encrypted"
            val result = login.consume(callback, 101)
            assertFalse(result.toString().contains(key))
            assertEquals(result.userId, zulip.connect(result.account).me.id)
            assertNull(server.takeRequest().headers["Authorization"])
            val profile = server.takeRequest()
            assertEquals("/api/v1/users/me", profile.url.encodedPath)
            assertTrue(Credentials.basic("alex+test@example.org", key) == profile.headers["Authorization"])
            assertThrows(ChatFailure::class.java) { login.consume(callback, 102) }
            assertThrows(IllegalStateException::class.java) { login.launchUrl() }
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `provider signup is independent of login and cannot change the organization or inject a login pad`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            val signup = "/accounts/register/social/github"
            for (url in listOf("//elsewhere.example.org$signup", "https://team.example.org:8443$signup", "/other",
                    "$signup?mobile_flow_otp=old", "$signup#fragment", "$signup/..", "$signup/%2e%2e")) {
                server.reply(fixture("server-settings-sso").replace(signup, url))
                val org = zulip.discover("team.example.org")
                assertNull(org.providers.single { it.name == "github" }.signup)
                assertNotNull(org.registration)
            }
        }
    }

    @Test fun `browser login filters unsafe launch URLs and consumes invalid expired and cancelled callbacks`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            for (url in listOf("//elsewhere.example.org/login", "http://team.example.org/login", "https://team.example.org:444/login",
                    "https://me@team.example.org/login", "/login#fragment", "/login?mobile_flow_otp=old", "file:///login")) {
                server.reply(fixture("server-settings-sso").replace("/accounts/login/social/saml/team", url))
                val org = zulip.discover("team.example.org")
                assertEquals("github", org.providers.single().name)
            }
            server.reply(fixture("server-settings-sso"))
            val org = zulip.discover("team.example.org")
            val base = "zulip://login?realm=https://team.example.org&user_id=1&email=alex%40example.org&otp_encrypted_api_key="
            fun attempt() = BrowserLogin(org, org.providers.last(), 0)
            fun callback(login: BrowserLogin): String {
                val otp = login.launchUrl().toHttpUrl().queryParameter("mobile_flow_otp")!!.hexToByteArray()
                return base + ByteArray(32) { (otp[it].toInt() xor 'x'.code).toByte() }.toHexString()
            }
            for (alter in listOf<(String) -> String>({ it.replace("team.example", "other.example") },
                    { it.replace("zulip://login", "zulip://login/path") }, { "$it&user_id=2" }, { "$it#extra" },
                    { it.replace("user_id=1", "user_id=0") }, { it.dropLast(1) }, { it.dropLast(1) + "g" })) {
                val login = attempt()
                val original = callback(login)
                val error = assertThrows(ChatFailure::class.java) { login.consume(alter(original), 1) }
                assertEquals(Problem.BrowserLogin, error.problem)
                assertThrows(ChatFailure::class.java) { login.consume(original, 2) }
            }
            val expired = attempt()
            assertThrows(ChatFailure::class.java) { expired.consume(callback(expired), BrowserLogin.lifetimeMillis) }
            val cancelled = attempt()
            val original = callback(cancelled)
            cancelled.close()
            assertThrows(ChatFailure::class.java) { cancelled.consume(original, 1) }
            assertEquals(8, server.requestCount)
        }
    }

    @Test fun `JWT login uses only the discovered origin and returns a profile ID for verification`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val zulip = server.client()
            val token = "example.payload.synthetic-sig_1"
            assertFalse(LoginServer.manual("team.example.org").jwtEndpoint)
            for (level in listOf(159, 160)) {
                server.reply(fixture("server-settings").replace("440", level.toString()))
                val org = zulip.discover("team.example.org")
                server.takeRequest()
                assertEquals(level >= 160, org.jwtEndpoint)
                val invalid = listOf("", "invalid", "a.b.", "a.b.c.d", "a.b. c", "a.b.c\n", "a.b.c?", "a..b")
                for (value in if (level < 160) invalid + token else invalid) {
                    assertEquals(Problem.Credentials, (runCatching { zulip.jwt(org, value) }.exceptionOrNull() as ChatFailure).problem)
                }
                if (level < 160) continue
                server.reply(fixture("jwt-login")); server.reply(fixture("profile"))
                val result = zulip.jwt(org, token)
                val exchange = server.takeRequest()
                assertEquals("POST", exchange.method)
                assertEquals("/api/v1/jwt/fetch_api_key", exchange.url.encodedPath)
                assertNull(exchange.headers["Authorization"])
                assertNull(exchange.url.query)
                assertEquals("token=$token&include_profile=true", exchange.body!!.utf8())
                assertEquals("https://team.example.org", result.account.origin)
                assertEquals(1L, result.userId)
                assertEquals(result.userId, zulip.connect(result.account).me.id)
                assertEquals(Credentials.basic("alex@example.org", "test-key"), server.takeRequest().headers["Authorization"])
            }
            assertEquals(4, server.requestCount)
        }
    }

    @Test fun `JWT rejection, redirects, malformed identities and transient errors never replay a token`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(fixture("server-settings"))
            val zulip = server.client()
            val org = zulip.discover("team.example.org")
            suspend fun denied(problem: Problem) {
                val error = runCatching { zulip.jwt(org, "example.payload.synthetic") }.exceptionOrNull() as ChatFailure
                assertEquals(problem, error.problem)
            }
            for (status in listOf(400, 401, 403, 307, 503)) {
                server.enqueue(MockResponse.Builder().code(status).addHeader("Location", "https://team.example.org/other")
                    .addHeader("Retry-After", "0").build())
                denied(if (status in 400..403) Problem.Credentials else Problem.Server)
            }
            val valid = fixture("jwt-login")
            for (invalid in listOf(fixture("login"), valid.replace("user_id\":1", "user_id\":0"),
                valid.replace("success", "error"), valid.replace("test-key", ""), valid.replace("test-key", "test key"))) {
                server.reply(invalid)
                denied(Problem.Server)
            }
            assertEquals(11, server.requestCount)
        }
    }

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
            assertNull(org.resetPassword)
            assertEquals("https://team.example.org/register/", org.registration?.launchUrl())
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
            assertEquals("https://team.example.org/accounts/password/reset/", email.resetPassword?.launchUrl())
            assertNull(LoginServer.manual("team.example.org").registration)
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
