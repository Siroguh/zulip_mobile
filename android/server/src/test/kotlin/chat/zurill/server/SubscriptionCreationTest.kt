package chat.zurill.server

import chat.zurill.core.*
import java.net.URLDecoder
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class SubscriptionCreationTest {
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private val profile = fixture("profile").replace("\"role\":100", "\"role\":100,\"is_bot\":false")
    private val queue = fixture("subscription-creation-queue")
    private val early = fixture("subscription-creation-early-queue")
    private val web = NewChannel("Reports", "A & B", ChannelAccess.Web, announce = true, defaultChannel = true,
        topics = TopicPolicy.GeneralOnly, folder = 5, retention = MessageRetention.Days(7))
    private val privateChannel = NewChannel("Reports", "A & B", ChannelAccess.Private)

    private fun MockWebServer.client(level: Int): ChannelApi {
        val account = Account.create("office.example.org", "alex@example.org", "test-key")
        val api = Api(OkHttpClient(), url("/").toString().dropLast(1), account)
        api.featureLevel = level
        return ChannelApi(api, Person(1, "Alex"))
    }

    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private fun MockWebServer.snapshot(data: String, actor: String = profile) {
        reply(actor); reply(data); reply("""{"result":"success"}""")
    }

    private fun MockWebServer.checkReads(): String {
        assertEquals("/api/v1/users/me", takeRequest().url.encodedPath)
        val request = takeRequest()
        assertEquals("/api/v1/register", request.url.encodedPath)
        val release = takeRequest()
        assertEquals("DELETE", release.method)
        assertEquals("/api/v1/events", release.url.encodedPath)
        return URLDecoder.decode(request.body!!.utf8(), Charsets.UTF_8)
    }

    private fun MockWebServer.checkWrite(): String {
        val write = takeRequest()
        assertEquals("POST", write.method)
        assertEquals("/api/v1/users/me/subscriptions", write.url.encodedPath)
        val read = takeRequest()
        assertEquals("GET", read.method)
        assertEquals(write.url, read.url)
        return URLDecoder.decode(write.body!!.utf8(), Charsets.UTF_8)
    }

    @Test fun `early creation checks the API alias not the delivery address and only subscribes self`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client(254)
            server.snapshot(early)
            val choices = client.subscriptionCreationChoices(254)
            assertEquals(listOf(ChannelAccess.Private), choices.access)
            assertTrue("\"realm_user\"" in server.checkReads())
            assertFalse(choices.valid(privateChannel.copy(folder = 5)))
            assertFalse(choices.valid(privateChannel.copy(topics = TopicPolicy.AllowEmpty)))
            assertFalse(choices.valid(privateChannel.copy(announce = true)))
            assertFalse(choices.valid(privateChannel.copy(subscribers = InitialSubscribers(false))))
            server.snapshot(early)
            server.reply(fixture("subscription-created-early"))
            server.reply(fixture("subscription-creation-early-verified"))
            val joined = client.createViaSubscription(privateChannel, choices) {}
            assertEquals(Channel(91, "Reports", true), joined?.channel)
            assertFalse("client_capabilities" in server.checkReads())
            assertEquals("""subscriptions=[{"name":"Reports","description":"A & B"}]&invite_only=true&history_public_to_subscribers=false""",
                server.checkWrite())
        }
    }

    @Test fun `level 416 checks groups then writes once and uses the verified subscription`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client(416)
            server.snapshot(queue)
            val choices = client.subscriptionCreationChoices(416)
            assertTrue(choices.valid(web))
            assertFalse(choices.valid(web.copy(defaultPush = true)))
            assertFalse(choices.valid(web.copy(permissions = mapOf(ChannelRule.Post to GroupPermission(setOf(1), emptySet())))))
            assertFalse(choices.valid(web.copy(subscribers = InitialSubscribers(others = listOf(ChannelSubscriber(Person(2, "Sam"), UserRole.Member))))))
            val options = server.checkReads()
            assertFalse("\"subscription\"" in options || "client_capabilities" in options)
            server.snapshot(queue)
            server.reply(fixture("subscription-created"))
            server.reply(fixture("subscription-creation-verified"))
            server.reply(fixture("default-channels").replace("\"stream_id\":10", "\"stream_id\":91").replace("general", "Reports"))
            val joined = client.createViaSubscription(web, choices) {}
            assertEquals(Channel(91, "Reports"), joined?.channel)
            assertEquals("#5599cc", joined?.options?.color)
            assertEquals(TopicPolicy.GeneralOnly, joined?.topics)
            val fields = server.checkReads()
            assertTrue("\"subscription\"" in fields)
            assertTrue("""client_capabilities={"archived_channels":true,"notification_settings_null":false}""" in fields.split('&'))
            assertEquals("""subscriptions=[{"name":"Reports","description":"A & B"}]&invite_only=false&announce=true&is_web_public=true&is_default_stream=true&folder_id=5&topics_policy="empty_topic_only"&message_retention_days=7""",
                server.checkWrite())
            val defaults = server.takeRequest()
            assertEquals("GET", defaults.method)
            assertEquals("/api/v1/streams", defaults.url.encodedPath)
            assertEquals("true", defaults.url.queryParameter("include_default"))
            assertEquals(9, server.requestCount)
        }
    }

    @Test fun `each group setting supersedes the older grant as soon as it is introduced`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            for (level in listOf(263, 264, 266, 280)) {
                val data = early.replace("254", level.toString()).replace("\"can_create_public_streams\":false",
                    """"can_create_public_streams":false,"realm_can_create_public_channel_group":{"direct_members":[1],"direct_subgroups":[]},
                        "realm_create_private_stream_policy":1,"realm_create_web_public_stream_policy":1""")
                server.snapshot(data)
                val choices = server.client(level).subscriptionCreationChoices(level)
                assertEquals(level >= 264, ChannelAccess.Organization in choices.access)
                assertEquals(level < 266, ChannelAccess.Private in choices.access)
                assertEquals(level in 264..279, ChannelAccess.Web in choices.access)
            }
        }
    }

    @Test fun `the dedicated endpoint stays separate and has no subscription fallback`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            assertTrue(runCatching { server.client(416).createChannel(privateChannel) }.exceptionOrNull() is ChatFailure)
            assertEquals(0, server.requestCount)
            server.enqueue(MockResponse.Builder().code(400).build())
            assertTrue(runCatching { server.client(417).createChannel(privateChannel) }.exceptionOrNull() is ChatFailure)
            assertEquals("/api/v1/channels/create", server.takeRequest().url.encodedPath)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `rejects stale access incomplete directories and existing names without subscribing`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client(416)
            server.snapshot(queue)
            val choices = client.subscriptionCreationChoices(416)
            for (name in listOf("NEWS", "old", "garden")) {
                server.snapshot(queue)
                assertNull(client.createViaSubscription(web.copy(name = name), choices) { fail() })
            }
            for (changed in listOf(queue.replace("\"members\":[1]", "\"members\":[]"), queue.replace("never_subscribed", "missing"),
                queue.replace("416", "417"), queue.replace("spectator_access\":true", "spectator_access\":false"))) {
                server.snapshot(changed)
                assertTrue(runCatching { client.createViaSubscription(web, choices) { fail() } }.exceptionOrNull() is ChatFailure)
            }
            server.snapshot(queue, profile.replace("100", "600"))
            assertTrue(client.subscriptionCreationChoices(416).access.isEmpty())
            for (level in listOf(253, 417)) {
                assertTrue(runCatching { server.client(level).subscriptionCreationChoices(level) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(27, server.requestCount)
        }
    }

    @Test fun `conflicting or lost receipts and mismatched channels never confirm or repeat the write`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val client = server.client(416)
            server.snapshot(queue)
            val choices = client.subscriptionCreationChoices(416)
            server.checkReads()
            val ok = fixture("subscription-created")
            val after = fixture("subscription-creation-verified")
            val receipts = listOf(
                null, "{}", ok.replace("\"1\"", "\"2\""),
                ok.replace("\"already_subscribed\":{}", "\"already_subscribed\":{\"1\":[\"Reports\"]}"),
                ok.replace("\"msg\"", "\"ignored_parameters_unsupported\":[\"is_web_public\"],\"msg\""),
                ok.replace("true", "false"),
            )
            for (receipt in receipts) {
                server.snapshot(queue)
                if (receipt == null) server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
                else server.reply(receipt)
                assertTrue(runCatching { client.createViaSubscription(web, choices) {} }.exceptionOrNull() is ChatFailure)
                server.checkReads()
                assertEquals("POST", server.takeRequest().method)
            }
            val mismatches = listOf(
                after.replace("creator_id\":1", "creator_id\":2"),
                after.replace("stream_id\":91", "stream_id\":30"),
                after.replace("is_web_public\":true", "is_web_public\":false"),
                after.replace("history_public_to_subscribers\":true", "history_public_to_subscribers\":false"),
                after.replace("folder_id\":5", "folder_id\":6"),
                after.replace("message_retention_days\":7", "message_retention_days\":30"),
                after.replace("empty_topic_only", "inherit"),
                after.replace("is_archived\":false", "is_archived\":true"),
                """{"result":"success","subscriptions":[]}""",
            )
            for (read in mismatches) {
                server.snapshot(queue); server.reply(ok); server.reply(read)
                assertTrue(runCatching { client.createViaSubscription(web, choices) {} }.exceptionOrNull() is ChatFailure)
                server.checkReads(); server.checkWrite()
            }
            assertEquals(3 + 4 * receipts.size + 5 * mismatches.size, server.requestCount)
        }
    }
}
