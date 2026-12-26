package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class PlanApiTest {
    private val account = Account.create("office.example.org", "alex@example.org", "test-key")
    private fun fixture(name: String) = json.parseToJsonElement(javaClass.getResource("/$name.json")!!.readText()).jsonObject
    private val queue = fixture("plan-queue")
    private val legacy = fixture("plan-legacy-user")
    private val member = JsonObject(legacy - "is_billing_admin")
    private fun JsonObject.with(key: String, value: JsonElement) = JsonObject(this + (key to value))
    private fun MockWebServer.reply(data: JsonObject) = enqueue(MockResponse.Builder().body(data.toString()).build())

    private suspend fun MockWebServer.load(snapshot: JsonObject? = queue, actor: JsonObject = member, level: Int = 530): PlanAccess? {
        val before = requestCount
        reply(actor)
        if (snapshot != null) {
            reply(snapshot)
            reply(buildJsonObject { put("result", "success") })
        }
        val result = Api(okhttp3.OkHttpClient(), url("/").toString().dropLast(1), account).planAccess(1, level)
        assertEquals(before + (if (snapshot == null) 1 else 3), requestCount)
        assertEquals("/api/v1/users/me", takeRequest().url.encodedPath)
        if (snapshot != null) {
            val registration = takeRequest()
            assertEquals("POST", registration.method)
            assertEquals("/api/v1/register", registration.url.encodedPath)
            val body = registration.body!!.utf8()
            assertEquals(level >= 363, "realm_billing" in body)
            assertEquals(level >= 363, "realm_user_groups" in body)
            val release = takeRequest()
            assertEquals("DELETE", release.method)
            assertEquals("/api/v1/events", release.url.encodedPath)
            assertEquals("queue_id=plans", release.body!!.utf8())
        }
        return result
    }

    @Test fun `billing follows direct and nested grants without role or legacy overrides`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val rule = "realm_can_manage_billing_group"
            val expected = PlanAccess(WorkspaceId(account.origin, 1), UserRole.Member, OrganizationPlan.Free, OrganizationType.OpenSource, false)
            assertEquals(expected, server.load())
            assertEquals(expected, server.load(queue.with(rule, JsonPrimitive(41))))
            assertEquals(expected, server.load(queue.with(rule, json.parseToJsonElement("""{"direct_members":[1],"direct_subgroups":[]}"""))))
            for (role in listOf(100, 200, 400)) {
                assertNull(server.load(queue.with(rule, JsonPrimitive(42)), legacy.with("role", JsonPrimitive(role))))
            }
            for (groups in listOf("""[{"id":40,"members":[1],"direct_subgroup_ids":[],"deactivated":true}]""",
                """[{"id":40,"members":["1"],"direct_subgroup_ids":[]}]""",
                """[{"id":40,"members":[],"direct_subgroup_ids":[40]}]""")) {
                assertNull(server.load(queue.with("realm_user_groups", json.parseToJsonElement(groups))))
            }
            assertNull(server.load(queue.with(rule, JsonPrimitive("40"))))
            assertNull(server.load(JsonObject(queue - rule), legacy))
            for (actor in listOf(member.with("role", JsonPrimitive(600)), member.with("user_id", JsonPrimitive(2)),
                member.with("is_bot", JsonPrimitive(true)), member.with("is_active", JsonPrimitive(false)), JsonObject(member - "is_bot"))) {
                assertNull(server.load(null, actor))
            }
        }
    }

    @Test fun `only verified organization pages and recognized permanent plans survive registration`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (bad in listOf("http://office.example.org", "https://office.example.org:8443", "https://office.example.org@elsewhere.example.org",
                "${account.origin}/a/..", "${account.origin}/?token=untrusted", "${account.origin}#fragment", "${account.origin}.invalid")) {
                assertNull(server.load(queue.with("realm_url", JsonPrimitive(bad))))
            }
            assertNull(server.load(queue.with("realm_uri", JsonPrimitive("https://other.example.org"))))
            assertNull(server.load(queue.with("demo_organization_scheduled_deletion_date", JsonPrimitive(1900000000))))
            for (plan in listOf(JsonPrimitive(4), JsonPrimitive(999), JsonPrimitive("2"))) {
                assertNull(server.load(queue.with("realm_plan_type", plan)))
            }
            assertNull(server.load(queue.with("zulip_feature_level", JsonPrimitive(362))))
            val pending = queue.with("realm_billing", buildJsonObject { put("has_pending_sponsorship_request", true) })
            assertEquals(listOf(PlanPage.Pricing, PlanPage.Pending), server.load(pending)?.pages)
            assertEquals(listOf(PlanPage.Pricing), server.load(JsonObject(queue - "realm_billing"))?.pages)
            assertEquals(listOf(PlanPage.Pricing), server.load(queue.with("realm_billing",
                buildJsonObject { put("has_pending_sponsorship_request", "false") }))?.pages)
        }
    }

    @Test fun `legacy owners and billing admins use the organization handoff without modern fields`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val old = buildJsonObject {
                put("result", "success"); put("queue_id", "plans"); put("zulip_feature_level", 237)
                put("realm_uri", account.origin); put("realm_plan_type", 1)
            }
            assertEquals(listOf(PlanPage.Manage), server.load(old, legacy, 237)?.pages)
            assertEquals(listOf(PlanPage.Manage), server.load(old, member.with("role", JsonPrimitive(100)), 237)?.pages)
            assertNull(server.load(null, member.with("role", JsonPrimitive(200)), 237))
            assertNull(server.load(null, legacy.with("is_billing_admin", JsonPrimitive("true")), 237))
        }
    }

    @Test fun `billing revocation and plan changes invalidate the visible menu`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.reply(legacy)
            val client = Zulip().connect(account, server.url("/").toString().dropLast(1))
            server.reply(fixture("account-queue").with("zulip_feature_level", JsonPrimitive(277)))
            server.reply(fixture("plan-legacy-events"))
            server.reply(buildJsonObject { put("result", "success") })
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.AccountChanged in changes)
            assertTrue(Change.OrganizationProfileChanged in changes)
            assertTrue(Change.OrganizationPermissions in changes)
        }
    }
}
