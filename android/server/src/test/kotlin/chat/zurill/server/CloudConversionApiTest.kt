package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class CloudConversionApiTest {
    private val origin = "https://fairly-quiet-meadow.zulipchat.com"
    private val account = Account.create(origin, "user7@example.org", "synthetic")
    private val queue = javaClass.getResource("/cloud-expiry-queue.json")!!.readText()
    private val data = json.parseToJsonElement(javaClass.getResource("/cloud-conversion.json")!!.readText()).jsonObject
    private val owner = data.getValue("owner").toString()
    private val converted = data.getValue("converted").toString()

    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.transport() = OkHttpClient.Builder().followRedirects(false).addInterceptor { chain ->
        val request = chain.request()
        check(request.url.toString().startsWith("$origin/api/v1/"))
        chain.proceed(request.newBuilder().url(url(request.url.encodedPath)).build())
    }.build()

    @Test fun `foreground registration and fresh checks agree and conversion only patches the reviewed field on the old host`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(owner)
            val client = Zulip(server.transport()).connect(account)
            server.reply(queue)
            server.reply("{}")
            val expiry = client.changes().first().filterIsInstance<CloudExpiry>().single()
            val org = expiry.organization
            assertEquals(1802592000L, org.deadline)
            assertEquals(WorkspaceId(origin, 7), org.workspace)
            val api = client as CloudConversionClient
            server.reply(queue)
            server.reply("{}")
            assertEquals(org, api.cloudExpiry()?.organization)
            server.reply(owner)
            assertEquals("alex@example.org", api.cloudOwner(org))
            server.reply(data.getValue("taken").toString())
            assertFalse(api.subdomainAvailable(org, "meadow-lab"))
            server.reply(data.getValue("available").toString())
            assertTrue(api.subdomainAvailable(org, "meadow-lab"))
            server.reply(converted)
            api.makePermanent(org, "meadow-lab")
            assertEquals(9, server.requestCount)
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            repeat(2) {
                assertEquals("/api/v1/register", server.takeRequest().url.encodedPath)
                val release = server.takeRequest()
                assertEquals("DELETE", release.method)
                assertEquals("queue_id=cloud-expiry", release.body!!.utf8())
            }
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            repeat(2) {
                val check = server.takeRequest()
                assertEquals("/api/v1/realm/subdomain/meadow-lab", check.url.encodedPath)
                assertNull(check.headers["Authorization"])
            }
            val write = server.takeRequest()
            assertEquals("/api/v1/realm", write.url.encodedPath)
            assertEquals("PATCH", write.method)
            assertEquals("string_id=meadow-lab", write.body!!.utf8())
            assertNotNull(write.headers["Authorization"])
        }
    }

    @Test fun `reject absent or malformed markers self hosting and ambiguous origins and release every snapshot`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = CloudConversionApi(Api(server.transport(), origin, account), 7)
            for (bad in listOf(queue.replace("530", "93"), queue.replace("realm_plan_type\": 2", "realm_plan_type\": 1"),
                queue.replace("demo_organization_scheduled_deletion_date", "other"), queue.replace("1802592000", "null"),
                queue.replace("1802592000", "\"1802592000\""), queue.replace("1802592000", "1802592000000"),
                queue.replace("1802592000", "1802592000.5"), queue.replace("1802592000", "0"), queue.replace("realm_uuid", "other"),
                queue.replace("realm_date_created", "other"), queue.replace("server_timestamp", "unknown"),
                queue.replaceFirst(origin, "$origin.evil.example"), queue.replaceFirst(origin, "http://fairly-quiet-meadow.zulipchat.com"),
                queue.replaceFirst(origin, "$origin/path"), queue.replace("realm_url", "other"))) {
                server.reply(bad)
                server.reply("{}")
                assertNull(client.cloudExpiry())
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
            }
            server.reply(queue.replace("530", "94").replace("realm_url", "other"))
            server.reply("{}")
            assertEquals(94, client.cloudExpiry()?.organization?.level)
            for (host in listOf("https://demo.example.org", "$origin:8443", "$origin.evil.example", "https://a.b.zulipchat.com",
                "https://user@sample.zulipchat.com", "http://sample.zulipchat.com")) assertFalse(TemporaryOrganization.cloudOrigin(host))
        }
    }

    @Test fun `only the same active human owner with a configured delivery address and unchanged credentials qualifies`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Api(server.transport(), origin, account)
            val client = CloudConversionApi(api, 7)
            server.reply(queue)
            server.reply("{}")
            val org = requireNotNull(client.cloudExpiry()).organization
            for (bad in listOf(owner.replace("user_id\":7", "user_id\":8"), owner.replace("is_active\":true", "is_active\":false"),
                owner.replace("is_bot\":false", "is_bot\":true"), owner.replace("100", "200"), owner.replace("is_owner\":true", "is_owner\":false"),
                owner.replace("user7@", "user8@"), owner.replace("delivery_email", "other"))) {
                server.reply(bad)
                assertNull(client.cloudOwner(org))
            }
            server.reply(owner.replace("alex@example.org", ""))
            assertEquals("", client.cloudOwner(org))
            val count = server.requestCount
            assertFalse(client.subdomainAvailable(org, "abc/def"))
            api.replaceKey(account, PersonalKey("replacement"))
            assertTrue(runCatching { client.makePermanent(org, "meadow-lab") }.exceptionOrNull() is ChatFailure)
            assertEquals(count, server.requestCount)
        }
    }

    @Test fun `success requires the exact new HTTPS origin in every returned alias`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = CloudConversionApi(Api(server.transport(), origin, account), 7)
            server.reply(queue)
            server.reply("{}")
            val org = requireNotNull(client.cloudExpiry()).organization
            val bad = listOf("""{"result":"success"}""", converted.replaceFirst("meadow-lab", "other"), converted.replace("https:", "http:"),
                converted.replace("meadow-lab", "meadow-lab@evil"), converted.replace(".com", ".com?token=redacted"),
                converted.replace("realm_url", "other"), converted.replace("success", "error"))
            for (response in bad) {
                server.reply(response)
                assertTrue(runCatching { client.makePermanent(org, "meadow-lab") }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(2 + bad.size, server.requestCount)
        }
    }
}
