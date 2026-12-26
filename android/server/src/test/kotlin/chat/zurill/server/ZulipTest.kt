package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.withTimeout
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.time.DayOfWeek

class ZulipTest {
    private val account = Account.create("office.example.org/", "alex@example.org", "test-key")
    private fun fixture(name: String) = javaClass.getResource("/$name.json")!!.readText()
    private suspend fun ChatClient.userChannels(id: Long) = channelMemberships(id).filter { it.subscribed }.map { it.info.channel }
    private fun MockWebServer.reply(body: String) = enqueue(MockResponse.Builder().body(body).build())
    private suspend fun MockWebServer.login(): ChatClient {
        start()
        reply(fixture("profile"))
        val client = Zulip().connect(account, url("/").toString().dropLast(1))
        val request = takeRequest()
        assertEquals("/api/v1/users/me", request.url.encodedPath)
        assertTrue(request.headers["Authorization"]!!.startsWith("Basic "))
        return client
    }

    @Test fun `a numeric role alone cannot establish presence`() {
        val members = json.decodeFromString<Members>(fixture("members")).members.associateBy { it.id }
        assertEquals(AccountKind.Bot, members.getValue(7).entry().accountKind)
        assertEquals(AccountKind.Human, members.getValue(3).entry().accountKind)
        val partial = json.decodeFromString<User>(fixture("profile"))
        assertEquals(UserRole.Owner, partial.entry().role)
        assertNull(partial.entry().accountKind)
        assertNull(json.decodeFromString<ProfileUser>(fixture("profile")).profile(emptyList(), emptyMap()).accountKind)
        assertEquals(AccountKind.Bot, members.getValue(7).copy(role = 0, owner = null).entry().accountKind)
    }

    @Test fun `sparse official metadata labels bots without granting management or inferring from contact details`() {
        val members = json.decodeFromString<Members>(fixture("bot-identities")).members
        val panel = UsersPanel(members.map(User::entry), level = 530)
        val bots = panel.matching(UserFilter.Bots, false, "", 1, emptySet())
        assertEquals(listOf(20L, 21L, 22L, 23L), bots.map { it.person.id })
        assertTrue(panel.matching(UserFilter.MyBots, false, "", 1, emptySet()).isEmpty())
        assertEquals(listOf(1L, 24L), panel.matching(UserFilter.People, false, "", 1, emptySet()).map { it.person.id })
        for (row in members.drop(1)) {
            val expected = when (row.id) {
                in 20L..23L -> AccountKind.Bot
                24L -> AccountKind.Human
                26L -> AccountKind.Conflict
                else -> null
            }
            val entry = row.entry()
            val card = json.decodeFromString<ProfileUser>(json.encodeToString(row)).profile(emptyList(), emptyMap())
            assertEquals(expected, row.accountKind)
            assertEquals(expected, entry.accountKind)
            assertEquals(expected, card.accountKind)
            assertNull(card.bot)
            assertFalse(row.bot)
            assertNotEquals(UserRole.Bot, entry.role)
            assertNull(entry.botOwner)
            if (expected == AccountKind.Bot || expected == AccountKind.Conflict) {
                assertFalse(entry.botIdentityKnown)
                assertTrue(panel.actions(1, entry).isEmpty())
                assertTrue(panel.roles(1, entry).isEmpty())
            }
        }
    }

    @Test fun `unresolved DM reads only public profile metadata and checks the requested ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val sparse = """{"user_id":20,"full_name":"Reports","role":400,"bot_type":2}"""
            val response = """{"user":$sparse,"result":"success","msg":""}"""
            server.reply(response)
            assertEquals(AccountKind.Bot, client.profileKind(20))
            val lookup = server.takeRequest()
            assertEquals("GET", lookup.method)
            assertEquals("/api/v1/users/20", lookup.url.encodedPath)
            assertNull(lookup.url.query)
            server.reply(response)
            assertNull(client.profileKind(21))
            server.reply(fixture("user-inaccessible"))
            assertNull(client.profileKind(13))
            server.reply(response)
            assertEquals(AccountKind.Bot, client.profile(20).accountKind)
            server.reply(sparse)
            val bot = Zulip().connect(account, server.url("/").toString().dropLast(1))
            assertEquals(AccountKind.Bot, bot.myKind)
            server.reply(sparse)
            assertEquals(AccountKind.Bot, bot.myAccount().accountKind)
            assertTrue(runCatching { bot.botStorage() }.exceptionOrNull() is ChatFailure)
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun `live account labels use public user fields and bot IDs and discard removed accounts`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("bot-identity-queue"))
            server.reply(fixture("bot-identity-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            assertTrue(Change.AccountKinds(mapOf(22L to AccountKind.Bot)) in batches.first())
            assertTrue(Change.People in batches.last())
            assertTrue(Change.AccountChanged in batches.last())
            assertEquals(mapOf(20L to AccountKind.Bot, 21L to AccountKind.Bot, 23L to AccountKind.Bot,
                24L to AccountKind.Human, 26L to AccountKind.Conflict, 1L to AccountKind.Bot),
                batches.last().filterIsInstance<Change.AccountKinds>().single().items)
        }
    }

    @Test fun `directory delivery addresses never fall back to API aliases or placeholder users`() {
        val members = json.decodeFromString<Members>(fixture("members")).members.associateBy { it.id }
        val maya = members.getValue(2)
        assertEquals("maya@example.org", maya.entry().deliveryEmail)
        assertNull(members.getValue(6).entry().deliveryEmail)
        assertNull(maya.copy(joined = "1970-01-01T00:00:00+00:00").entry().deliveryEmail)
        assertNull(maya.copy(deliveryEmail = " ").entry().deliveryEmail)
        assertEquals("build-bot@demo.example.org", members.getValue(7).entry().deliveryEmail)
        assertNull(members.getValue(9).entry().deliveryEmail)
    }

    @Test fun `storage requires a signed in bot and always sends an explicit single key even on delete`() = runBlocking {
        MockWebServer().use { server ->
            val human = server.login()
            assertTrue(runCatching { human.botStorage() }.exceptionOrNull() is ChatFailure)
            assertTrue(runCatching { human.writeBotEntry("key", null) }.exceptionOrNull() is ChatFailure)
            assertEquals(1, server.requestCount)
            server.reply("""{"user_id":7,"full_name":"Build reports","is_bot":true,"role":400}""")
            val client = Zulip().connect(account, server.url("/").toString().dropLast(1))
            assertEquals(AccountKind.Bot, client.myKind)
            server.takeRequest()
            server.reply(fixture("bot-storage"))
            assertEquals("Ready for review.\nNext: Android", client.botStorage()["release notes"])
            assertEquals("GET", server.takeRequest().method)
            suspend fun change(key: String, value: String?): String {
                server.reply("""{"result":"success"}""")
                client.writeBotEntry(key, value)
                val request = server.takeRequest()
                assertEquals("/api/v1/bot_storage", request.url.encodedPath); assertNull(request.url.query)
                assertEquals(if (value == null) "DELETE" else "PUT", request.method)
                return java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8")
            }
            assertEquals("""storage={"café & tea":"a\n\"b\""}""", change("café & tea", "a\n\"b\""))
            assertEquals("""storage={"key":""}""", change("key", ""))
            assertEquals("""keys=["café & tea"]""", change("café & tea", null))
            assertEquals("""keys=[""]""", change("", null))
            server.reply("""{"result":"success","storage":{"key":12}}""")
            assertTrue(runCatching { client.botStorage() }.exceptionOrNull() is ChatFailure)
            server.reply("""{"result":"success","ignored_parameters_unsupported":["keys"]}""")
            assertTrue(runCatching { client.writeBotEntry("key", null) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `demo bot keeps its own storage in memory and rejects missing keys`() = runBlocking {
        fun demo() = DemoClient(load = { name -> fixture(name.removeSuffix(".json")).let {
            if (name == "members.json") it.replace("\"role\":100,\"is_bot\":false", "\"role\":400,\"is_bot\":true") else it
        } })
        val client = demo()
        assertEquals(UserRole.Bot, client.myAccount().role)
        client.writeBotEntry("empty", null)
        assertFalse("empty" in client.botStorage()); assertEquals("", demo().botStorage()["empty"])
        assertTrue(runCatching { client.writeBotEntry("empty", null) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `usage charts match the demo, group at UTC midnight and keep personal categories separate`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val data = json.parseToJsonElement(fixture("usage-charts")) as kotlinx.serialization.json.JsonObject
        MockWebServer().use { server ->
            val client = server.login()
            for ((chart, name) in UsageChart.entries.zip(listOf("messages_sent_over_time", "messages_read_over_time",
                "number_of_humans", "messages_sent_by_message_type", "messages_sent_by_client"))) {
                server.reply(data.getValue(name).toString())
                val history = client.usageHistory(chart)
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/v1/analytics/chart_data", request.url.encodedPath)
                assertEquals("chart_name=$name", request.url.query)
                assertTrue(request.headers["Authorization"]!!.startsWith("Basic "))
                val expected = demo.usageHistory(chart)
                assertEquals(expected.everyone, history.everyone)
                assertEquals(expected.personal, history.personal)
                when (chart) {
                    UsageChart.Sent -> {
                        assertEquals(listOf(15L, 11L), history.everyone.map { it.counts["human"] })
                        assertEquals(listOf(4L, 2L), history.personal!!.map { it.counts["human"] })
                        assertEquals(1797656400L, history.through)
                    }
                    UsageChart.People -> assertNull(history.personal)
                    UsageChart.Clients -> assertFalse("Desktop app" in history.personal!!.first().counts)
                    else -> assertTrue(history.everyone.isNotEmpty())
                }
            }
        }
    }

    @Test fun `usage charts reject uneven, negative, overflowing or mismatched series`() = runBlocking {
        val valid = """{"result":"success","frequency":"hour","end_times":[3600,7200],"everyone":{"read":[12,5]},"user":{"read":[0,1]}}"""
        MockWebServer().use { server ->
            val client = server.login()
            for (bad in listOf(valid.replace("hour", "day"), valid.replace("7200", "7201"), valid.replace("7200", "3600"),
                valid.replace("12,5", "12"), valid.replace("12,5", "-1,5"), valid.replace("12,5", "${Long.MAX_VALUE},1"),
                valid.replace("read", "bot"), valid.replace("success", "error"), valid.replace("user", "absent"))) {
                server.reply(bad)
                assertEquals(Problem.Server, (runCatching { client.usageHistory(UsageChart.Read) }.exceptionOrNull() as ChatFailure).problem)
            }
        }
    }

    @Test fun `member creation posts only the reviewed identity and password and checks the assigned ID`() = runBlocking {
        val member = NewMember("Taylor Reed", "taylor+demo@example.org")
        val secret = " demo +&=123 "
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 530)
            server.reply(fixture("created-user"))
            assertEquals(25L, client.createUser(member, secret))
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/users", request.url.encodedPath)
            assertNull(request.url.query)
            val form = request.body!!.utf8().split('&').map { java.net.URLDecoder.decode(it, "UTF-8") }
            assertTrue(form == listOf("email=${member.email}", "password=$secret", "full_name=${member.name}"))
            for (bad in listOf("""{"result":"success"}""", """{"result":"success","user_id":0}""",
                """{"result":"success","user_id":"25"}""", """{"result":"success","user_id":25,"ignored_parameters_unsupported":["password"]}""")) {
                server.reply(bad)
                assertEquals(Problem.Server, (runCatching { client.createUser(member, secret) }.exceptionOrNull() as ChatFailure).problem)
                server.takeRequest()
            }
            server.enqueue(MockResponse.Builder().code(400).body("""{"result":"error","code":"BAD_REQUEST"}""").build())
            assertEquals(Problem.Rejected, (runCatching { client.createUser(member, secret) }.exceptionOrNull() as ChatFailure).problem)
            server.takeRequest()
            server.registerLevel(client, 29)
            server.reply("""{"result":"success"}""")
            assertNull(client.createUser(member, secret))
        }
    }

    @Test fun `demo creates a member visible to the directory and rejects duplicate addresses`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val input = NewMember("Taylor Reed", "taylor@example.org")
        val id = client.createUser(input, "Demo-only 123")
        val created = client.organizationUsers().single { it.person.id == id }
        assertEquals(UserRole.Member, created.role)
        assertEquals(input.email, created.visibleEmail)
        assertTrue(created.active)
        assertEquals(input.name, client.people().single { it.id == id }.name)
        assertEquals(Problem.Rejected, (runCatching { client.createUser(input.copy(email = input.email.uppercase()), "Demo-only 123") }
            .exceptionOrNull() as ChatFailure).problem)
        assertEquals(1, client.people().count { it.name == input.name })
    }

    @Test fun `topic summaries use exact narrows and render the returned HTML only after explicit requests`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(20, "design"), "Layout & café")
            assertTrue(runCatching { client.summarize(thread) }.exceptionOrNull() is ChatFailure)
            assertEquals(1, server.requestCount)
            val registration = fixture("preferences-queue").replace("\"server_can_summarize_topics\":true,",
                "\"server_can_summarize_topics\":true, \"realm_can_summarize_topics_group\":9,")
            for (disabled in listOf(registration.replace("\"server_can_summarize_topics\":true", "\"server_can_summarize_topics\":false"),
                registration.replace(":530", ":349"), registration.replace("\"realm_can_summarize_topics_group\":9", "\"realm_can_summarize_topics_group\":{}"))) {
                server.reply(disabled); server.reply("{}")
                assertNull(client.changes().first().filterIsInstance<Change.Topics>().singleOrNull()?.rules?.summarize)
                repeat(2) { server.takeRequest() }
            }
            server.reply(registration); server.reply(fixture("topic-summary-events")); server.reply("{}")
            val grants = withTimeout(5_000) { client.changes().take(2).toList() }.map { changes ->
                changes.filterIsInstance<Change.Topics>().single().rules.summarize
            }
            assertEquals(listOf(GroupPermission(emptySet(), setOf(9)), GroupPermission(setOf(1), setOf(12))), grants)
            repeat(3) { server.takeRequest() }
            for (topic in listOf(thread.topic, "")) {
                server.reply(fixture("topic-summary"))
                val summary = client.summarize(thread.copy(topic = topic))
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/v1/messages/summary", request.url.encodedPath)
                assertEquals(setOf("narrow"), request.url.queryParameterNames)
                assertEquals("""[{"operator":"channel","operand":"20"},{"operator":"topic","operand":"$topic"}]""", request.url.queryParameter("narrow"))
                assertTrue(summary.previewRuns.any { it.bold && it.text == "Inbox layout" })
                assertEquals(3, summary.blocks.count { it is Block.Item })
            }
            for (invalid in listOf("{}", """{"result":"success","summary":42}""", """{"result":"success","summary":"<p></p>"}""",
                """{"result":"success","summary":"wrong scope","ignored_parameters_unsupported":["narrow"]}""")) {
                server.reply(invalid)
                assertTrue(runCatching { client.summarize(thread) }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
            }
        }
    }

    @Test fun `revalidating earlier messages requests exact IDs without range parameters or an anchor`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val ids = setOf(36L, 33L, 34L)
            assertFalse(client.supportsMessageIds)
            assertTrue(runCatching { client.messagesById(ids) }.exceptionOrNull() is ChatFailure)
            assertEquals(1, server.requestCount)
            for (level in listOf(300, 334)) {
                server.reply(fixture("preferences-queue").replace("\"zulip_feature_level\":530", "\"zulip_feature_level\":$level"))
                server.reply("{}")
                client.changes().first()
                repeat(2) { server.takeRequest() }
                assertTrue(client.supportsMessageIds)
                server.reply(fixture("messages-by-id"))
                val rows = client.messagesById(ids)
                val url = server.takeRequest().url
                assertEquals("/api/v1/messages", url.encodedPath)
                assertEquals(setOf("message_ids", "apply_markdown") + if (level >= 334) setOf("allow_empty_topic_name") else emptySet(), url.queryParameterNames)
                assertEquals("[33,34,36]", url.queryParameter("message_ids"))
                assertEquals("true", url.queryParameter("apply_markdown"))
                assertEquals(listOf(33L, 36L), rows.map { it.id })
                assertEquals("", (rows.first().conversation as Conversation.Thread).topic)
                assertFalse(rows.first().unread)
                assertEquals("dm:3", rows.last().conversation.key)
            }
            val body = fixture("messages-by-id")
            for (invalid in listOf(body.replace("\"id\": 36", "\"id\": 33"), body.replace("\"id\": 36", "\"id\": 99"),
                    """{"result":"success","messages":[],"ignored_parameters_unsupported":["message_ids"]}""")) {
                server.reply(invalid)
                assertTrue(runCatching { client.messagesById(ids) }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
            }
        }
    }

    @Test fun `push device lookup is scoped and only the selected device gets an encrypted test`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            assertTrue(runCatching { client.testPush(42) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("push-device-events"))
            server.reply("{}")
            val edits = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.PushDevices in edits)
            assertTrue(server.takeRequest().body!!.utf8().contains("%22device%22"))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("push-devices"))
            server.reply("{}")
            val devices = client.pushDevices()
            val request = server.takeRequest()
            assertEquals("/api/v1/register", request.url.encodedPath)
            assertEquals("""event_types=[]&fetch_event_types=["realm","device"]&include_subscribers=false""",
                java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            assertEquals("queue_id=devices-demo", server.takeRequest().body!!.utf8())
            assertEquals(listOf(42L, 57L, 32L, 61L), devices.map { it.id })
            assertTrue(devices[1].pending)
            assertEquals(PushIssue.UpdateApp, devices[2].issue)
            assertEquals(42L, devices.single { it.active }.id)
            assertFalse(devices.toString().contains("AAAA"))
            server.reply("""{"result":"success","msg":""}""")
            client.testPush(42)
            val test = server.takeRequest()
            assertEquals("POST", test.method)
            assertEquals("/api/v1/mobile_push/e2ee/test_notification", test.url.encodedPath)
            assertEquals("device_id=42", test.body!!.utf8())
            assertNotNull(test.headers["Authorization"])
            server.enqueue(MockResponse.Builder().code(400).body("""{"code":"NO_ACTIVE_PUSH_DEVICE"}""").build())
            assertEquals(Problem.Rejected, (runCatching { client.testPush(42) }.exceptionOrNull() as ChatFailure).problem)
            server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
            server.reply("""{"result":"success"}""")
            assertTrue(runCatching { client.testPush(42) }.exceptionOrNull() is ChatFailure)
            assertEquals(9, server.requestCount)
        }
    }

    @Test fun `push device registration sends only sealed tokens and supports independent rotations and scoped removal`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Api(okhttp3.OkHttpClient(), server.url("/").toString().dropLast(1), account)
            suspend fun load(removing: Boolean = false): PushRegistration {
                server.reply(fixture("profile"))
                server.reply(fixture("push-devices").let { if (removing) it.replace("true", "false") else it })
                server.reply("{}")
                val registration = api.pushRegistration(1, removing)
                assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
                assertEquals("/api/v1/register", server.takeRequest().url.encodedPath)
                assertEquals("DELETE", server.takeRequest().method)
                return registration
            }
            fun fields(endpoint: String): Map<String, String> {
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/$endpoint", request.url.encodedPath)
                val body = request.body?.utf8().orEmpty()
                assertFalse(body.contains("synthetic-fcm-token"))
                return body.split('&').filter(String::isNotEmpty).associate {
                    it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('='), "UTF-8")
                }
            }
            val push = load()
            server.reply(fixture("push-client"))
            assertEquals(82L, push.create())
            assertTrue(fields("register_client_device").isEmpty())
            val token = PushToken.seal("synthetic-fcm-token", 1796983200, ByteArray(32)) { data, _ ->
                assertEquals("""{"token":"synthetic-fcm-token","token_kind":"fcm","timestamp":1796983200}""", data.decodeToString())
                ByteArray(data.size + 48) { 1 }
            }
            val key = PushKey(0xffffffffL, ByteArray(32) { it.toByte() })
            val success = """{"result":"success"}"""
            assertTrue(runCatching { push.register(82, null, token) }.isFailure)
            assertTrue(runCatching { push.register(99, key, token) }.isFailure)
            server.reply(success)
            push.register(82, key, token)
            val all = fields("mobile_push/register")
            assertEquals(setOf("device_id", "push_key_id", "push_key", "token_kind", "token_id", "bouncer_public_key", "encrypted_push_registration"), all.keys)
            assertEquals("82", all["device_id"])
            assertEquals("4294967295", all["push_key_id"])
            assertArrayEquals(byteArrayOf(0x31) + key.bytes, java.util.Base64.getDecoder().decode(all["push_key"]))
            assertEquals("fcm", all["token_kind"])
            assertEquals("IN/c9cxUdwc=", all["token_id"])
            assertEquals(token.sealed, all["encrypted_push_registration"])
            assertEquals(token.publicKey, all["bouncer_public_key"])
            server.reply(success)
            push.register(42, key, null)
            assertEquals(setOf("device_id", "push_key_id", "push_key"), fields("mobile_push/register").keys)
            server.reply(success)
            push.register(42, null, token)
            assertEquals(setOf("device_id", "token_kind", "token_id", "bouncer_public_key", "encrypted_push_registration"), fields("mobile_push/register").keys)
            val removal = load(removing = true)
            assertTrue(runCatching { removal.create() }.isFailure)
            removal.remove(82)
            server.reply(success)
            removal.remove(42)
            assertEquals(mapOf("device_id" to "42"), fields("remove_client_device"))
            assertEquals(11, server.requestCount)
        }
    }

    @Test fun `registration rejects a mismatched account missing removal and ambiguous device creation`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val api = Api(okhttp3.OkHttpClient(), server.url("/").toString().dropLast(1), account)
            server.reply(fixture("profile"))
            assertTrue(runCatching { api.pushRegistration(2) }.exceptionOrNull() is ChatFailure)
            for (snapshot in listOf(fixture("push-devices").replace("530", "469"), fixture("push-devices").replace("true", "false"))) {
                server.reply(fixture("profile")); server.reply(snapshot); server.reply("{}")
                assertTrue(runCatching { api.pushRegistration(1) }.exceptionOrNull() is ChatFailure)
            }
            server.reply(fixture("profile")); server.reply(fixture("push-devices")); server.reply("{}")
            val push = api.pushRegistration(1)
            for (id in listOf("0", "42", "\"82\"", "null")) {
                server.reply("""{"result":"success","device_id":$id}""")
                assertTrue(runCatching { push.create() }.exceptionOrNull() is ChatFailure)
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["push_key"]}""")
            assertTrue(runCatching { push.register(42, PushKey(0, ByteArray(32)), null) }.exceptionOrNull() is ChatFailure)
            assertEquals(15, server.requestCount)
        }
    }

    @Test fun `encrypted push routes require authenticated bytes matching the account and participants`() {
        val rows = kotlinx.serialization.json.Json.parseToJsonElement(fixture("push-payloads")) as kotlinx.serialization.json.JsonArray
        val id = WorkspaceId("https://demo.example.org", 1)
        val data = mapOf("push_key_id" to "4294967295", "encrypted_data" to "A".repeat(60))
        fun open(text: String): PushPayload? {
            val bytes = text.toByteArray()
            val result = PushPayload.open(data, id) { key, box ->
                assertEquals(4294967295L, key)
                assertEquals(45, box.size)
                bytes
            }
            assertTrue(bytes.all { it == 0.toByte() })
            return result
        }
        val dm = rows[0].toString()
        assertEquals(AlertTarget(112, setOf(1, 3)), (open(dm) as PushPayload.Message).target)
        val topic = AlertTarget(113, null, true, AlertTarget.topic(20, "Type scale"))
        assertEquals(topic, (open(rows[1].toString()) as PushPayload.Message).target)
        assertEquals(topic.copy(message = 114), (open(rows[4].toString()) as PushPayload.Message).target)
        assertEquals(AlertTarget.topic(20, ""), (open(rows[5].toString()) as PushPayload.Message).target.topic)
        assertNull(open(rows[1].toString().replace("\"topic\"", "\"missing\"")))
        assertNull(open(rows[1].toString().replace("\"Type scale\"", "42")))
        assertEquals(setOf(112L, 113L), (open(rows[2].toString()) as PushPayload.Remove).ids)
        assertEquals(1796983202L, (open(rows[3].toString()) as PushPayload.Test).time)
        for (invalid in listOf(dm.replace("demo.", "other."), dm.replace("https://", ""), dm.replace("user_id\":1", "user_id\":2"),
            dm.replace("[1,3]", "[3]"), dm.replace("[1,3]", "[1,2]"), dm.replace("[1,3]", "[1,1,3]"), dm.replace("112", "-1"), "{}"))
            assertNull(open(invalid))
        assertNull(PushPayload.open(data, id) { _, _ -> null })
        for (invalid in listOf(mapOf("event" to "message"), data + ("push_key_id" to "4294967296"), data + ("encrypted_data" to "AA==")))
            assertNull(PushPayload.open(invalid, id) { _, _ -> error("unexpected decrypt") })
    }

    @Test fun `push previews use only selected fields of the matching decrypted payload`() {
        val rows = kotlinx.serialization.json.Json.parseToJsonElement(fixture("push-payloads")) as kotlinx.serialization.json.JsonArray
        val data = mapOf("push_key_id" to "8", "encrypted_data" to "A".repeat(60), "sender_full_name" to "Outside", "content" to "Outside")
        val all = AlertDetails(true, true, true)
        fun message(text: String, details: AlertDetails = all, user: Long = 1): PushPayload.Message? {
            val bytes = text.toByteArray()
            val result = PushPayload.open(data, WorkspaceId("https://demo.example.org", user), details) { _, _ -> bytes }
            assertTrue(bytes.all { it == 0.toByte() })
            return result as? PushPayload.Message
        }
        val channel = rows[1].toString()
        assertNull(message(channel, user = 2))
        assertNull(message(channel, AlertDetails())!!.preview)
        assertNull(message(channel, all.forDelivery(false))!!.preview)
        val locked = AlertDetails(destination = true, lockScreen = true).forDelivery(false)
        assertNull(message(channel, locked, user = 2))
        val destination = message(channel, locked)!!.preview!!
        assertEquals("#design › Type scale", destination.thread)
        assertNull(destination.sender)
        assertNull(destination.text)
        assertNull(message(rows[4].toString())!!.preview)
        val preview = message(channel)!!.preview!!
        assertEquals("Casey Lee", preview.sender)
        assertEquals("#design › Type scale", preview.thread)
        assertEquals("Example Results (…)", preview.text)
        for (invalid in listOf("```spoiler", "<div class='spoiler-content'>")) {
            assertNull(message(channel.replace("Example", invalid))!!.preview!!.text)
        }
        val dm = message(rows[0].toString().replace("[1,3]", "[1,3,7]"), AlertDetails(destination = true))!!.preview!!
        assertEquals(3, dm.directSize)
        assertNull(dm.sender)
        assertNull(dm.text)
    }

    @Test fun `unsupported and incomplete registrations fail closed and release their queues`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue")); server.reply("{}")
            client.changes().first()
            repeat(2) { server.takeRequest() }
            val data = fixture("push-devices")
            for (bad in listOf(data.replace("530", "467"), data.replace("true", "false"), data.replace("\"42\"", "\"042\""),
                data.replace("\"push_key_id\":1234,", ""), data.replace("\"AAAAAAAAAAE=\"", "false"))) {
                server.reply(bad); server.reply("{}")
                assertTrue(runCatching { client.pushDevices() }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
                assertEquals("DELETE", server.takeRequest().method)
            }
        }
    }

    @Test fun `personal key verification uses anonymous same-origin login and rotation switches the active credential once`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for (reply in listOf(fixture("login").replace("alex@", "other@"), fixture("login").replace("test-key", "changed"), fixture("login"))) {
                server.reply(fixture("server-settings"))
                server.reply(reply)
                val result = runCatching { client.unlockPersonalKey("alex", "password + test") }
                val discovery = server.takeRequest()
                val login = server.takeRequest()
                assertNull(discovery.headers["Authorization"])
                assertNull(login.headers["Authorization"])
                assertEquals("/api/v1/server_settings", discovery.url.encodedPath)
                assertEquals("/api/v1/fetch_api_key", login.url.encodedPath)
                assertEquals("username=alex&password=password+%2B+test", login.body!!.utf8())
                if (reply == fixture("login")) assertTrue(result.getOrThrow().value == account.key)
                else assertTrue(result.exceptionOrNull() is ChatFailure)
            }
            val reviewed = client.unlockPersonalKey(null, null)
            server.reply(fixture("personal-key"))
            val next = client.regeneratePersonalKey(reviewed)
            val change = server.takeRequest()
            assertEquals("POST", change.method)
            assertEquals("/api/v1/users/me/api_key/regenerate", change.url.encodedPath)
            assertEquals("", change.body!!.utf8())
            assertTrue(change.headers["Authorization"] == okhttp3.Credentials.basic(account.email, account.key))
            assertTrue(next.value == "synthetic-replacement-key")
            assertTrue(runCatching { client.regeneratePersonalKey(reviewed) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("profile"))
            client.myAccount()
            assertTrue(server.takeRequest().headers["Authorization"] == okhttp3.Credentials.basic(account.email, next.value))
            assertEquals(9, server.requestCount)
        }
    }

    @Test fun `malformed and retryable personal key responses never install a credential or replay regeneration`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val reviewed = client.unlockPersonalKey(null, null)
            for (bad in listOf("null", "123", "\"test-key\"", "\"two words\"", "\"\"")) {
                server.reply("""{"result":"success","msg":"","api_key":$bad}""")
                assertTrue(runCatching { client.regeneratePersonalKey(reviewed) }.exceptionOrNull() is ChatFailure)
            }
            server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
            server.reply(fixture("personal-key"))
            assertTrue(runCatching { client.regeneratePersonalKey(reviewed) }.exceptionOrNull() is ChatFailure)
            assertEquals(7, server.requestCount)
            assertTrue(client.unlockPersonalKey(null, null).value == account.key)
        }
    }

    @Test fun `profile field writes keep stable choice keys and use sparse or legacy forms by server level`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("profile-fields"))
            val fields = client.customFields()
            assertEquals("/api/v1/realm/profile_fields", server.takeRequest().url.encodedPath)
            assertEquals((1L..8L).toList(), fields.map { it.id })
            val team = fields[1]
            assertEquals(listOf("ux", "dev"), team.spec.choices.map { it.key })
            suspend fun change(action: FieldChange, method: String, suffix: String, level: Int = 530): String {
                val create = method == "POST"
                server.reply(if (create) fixture("profile-field-created") else """{"result":"success"}""")
                assertEquals(if (create) 29L else null, client.changeCustomFields(action, level))
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/realm/profile_fields$suffix", request.url.encodedPath)
                return java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8")
            }
            val account = fields.single { it.id == 6L }
            assertEquals("github", account.spec.provider)
            assertEquals("use_for_user_matching=false", change(FieldChange.Write(account, account.spec.copy(matching = false)), "PATCH", "/6"))
            assertEquals("""field_type=7&field_data={"subtype":"gitlab"}""",
                change(FieldChange.Write(null, FieldSpec(FieldKind.External, "GitLab", provider = "gitlab")), "POST", ""))
            val update = team.spec.copy(choices = listOf(FieldChoice("dev", "Engineering"), FieldChoice("ux", "Research")))
            assertEquals("""field_data={"dev":{"text":"Engineering","order":"0"},"ux":{"text":"Research","order":"1"}}""",
                change(FieldChange.Write(team, update), "PATCH", "/2"))
            val about = fields[3]
            val blank = FieldChange.Write(about, about.spec.copy(hint = ""))
            assertEquals("hint=", change(blank, "PATCH", "/4", 252))
            assertEquals("name=About&hint=&field_data={}&display_in_profile_summary=false&required=false", change(blank, "PATCH", "/4", 251))
            assertEquals("name=About&hint=&field_data={}", change(blank, "PATCH", "/4", 145))
            assertEquals("order=[8,7,6,5,4,3,2,1]", change(FieldChange.Reorder(fields.map { it.id }.reversed()), "PATCH", ""))
            assertEquals("", change(FieldChange.Delete(team), "DELETE", "/2"))
            server.reply(fixture("account-queue"))
            server.reply(fixture("profile-field-events"))
            server.reply("{}")
            val edits = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.People in edits && Change.ProfileFields in edits)
        }
    }

    @Test fun `unrecognized field data cannot silently lose options or URL patterns on edit`() {
        for (invalid in listOf("""{"a":{"order":"0","text":"Valid"},"b":{"order":"1"}}""",
                """{"a":{"order":"0","text":4}}""", """{"a":{"order":"0","text":"Valid","future":true}}""")) {
            assertEquals(FieldKind.Unknown, FieldDefinition(1, "Team", 3, 0, data = invalid).customField().spec.kind)
        }
        val invalid = FieldDefinition(2, "Site", 7, 0, data = """{"subtype":"custom","url_pattern":[]}""")
        assertEquals(FieldKind.Unknown, invalid.customField().spec.kind)
    }

    @Test fun `demo schema changes preserve selections by key and immediately update profiles and mention matching`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val defaults = client.organizationDefaults()
        assertEquals(ExternalProvider("GitLab", "GitLab username"), defaults.externalProviders["gitlab"])
        suspend fun team() = client.profile(2).fields.single { it.id == 2L }
        val before = client.customFields().single { it.id == 2L }
        val renamed = before.spec.copy(choices = listOf(FieldChoice("ux", "Design team"), FieldChoice("dev", "Engineering")))
        client.changeCustomFields(FieldChange.Write(before, renamed), defaults.level)
        assertEquals("Design team", team().display)
        client.changeCustomFields(FieldChange.Write(before.copy(spec = renamed), renamed.copy(choices = renamed.choices.drop(1))), defaults.level)
        assertTrue(team().empty)
        client.changeCustomFields(FieldChange.Write(client.customFields().single { it.id == 2L }, renamed), defaults.level)
        assertTrue(team().empty)
        val github = client.customFields().single { it.id == 6L }
        assertTrue("pixelmaya" in client.mentionPeople().aliases[2L].orEmpty())
        client.changeCustomFields(FieldChange.Delete(github), defaults.level)
        assertFalse("pixelmaya" in client.mentionPeople().aliases[2L].orEmpty())
        assertFalse(client.profile(2).fields.any { it.id == github.id })
    }

    @Test fun `workplace assignment is read separately and a direct change posts only the member delta`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val sample = fixture("workplace-group")
            val rule = sample.substringAfter("\"realm_workplace_users_group\": ").substringBefore(",\n")
            server.reply(fixture("organization-permissions").replace("\"realm_workplace_users_group\":9", "\"realm_workplace_users_group\":$rule"))
            server.reply("{}")
            val workplace = client.organizationDefaults().permissions!!.workplace!!
            assertEquals(GroupPermission(setOf(5), setOf(14)), workplace)
            server.takeRequest(); server.takeRequest()
            server.reply(sample)
            val group = client.groups().single { it.id in workplace.groups }
            assertEquals(setOf(15L), group.subgroups); server.takeRequest()
            suspend fun change(members: Set<Long>, expected: String) {
                server.reply("""{"result":"success"}""")
                client.saveGroup(GroupEdit(GroupAction.Members, group, group.copy(members = members)))
                val request = server.takeRequest()
                assertEquals("POST", request.method); assertEquals("/api/v1/user_groups/14/members", request.url.encodedPath)
                assertEquals(expected, java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            change(group.members + 4L, "add=[4]")
            change(group.members - 2L, "delete=[2]")
        }
    }

    @Test fun `organization permissions require complete fields supported by this server and plan`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun grants(text: String): OrganizationRules? {
                server.reply(text)
                server.reply("{}")
                val rules = client.organizationDefaults().permissions
                assertEquals("/api/v1/register", server.takeRequest().url.encodedPath)
                assertEquals("DELETE", server.takeRequest().method)
                return rules
            }
            val queue = fixture("organization-permissions")
            val all = requireNotNull(grants(queue))
            assertEquals(24, all.values.size)
            assertEquals(OrganizationRule.entries.toSet(), all.options.keys)
            assertEquals(GroupPermission(setOf(1), emptySet()), all.values[OrganizationRule.CreateGroups])
            assertTrue(all.options.getValue(OrganizationRule.WebChannel).systemOnly)
            assertNull(grants(queue.replace("530", "325")))
            val limited = requireNotNull(grants(queue.replace("530", "350").replace("\"realm_plan_type\":1", "\"realm_plan_type\":2")
                .replace("\"realm_enable_spectator_access\":true", "\"realm_enable_spectator_access\":false")
                .replace("\"direct_members\":[1]", "\"direct_members\":[1,null]")
                .replaceFirst("\"allowed_system_groups\":[]", "\"allowed_system_groups\":null")))
            assertEquals(setOf(OrganizationRule.Directory, OrganizationRule.CreateGroups), limited.planLocked)
            assertTrue(limited.values.keys.none { it.level > 350 })
            assertFalse(OrganizationRule.WebChannel in limited.values)
            assertFalse(OrganizationRule.PublicChannel in limited.values)
            assertFalse(OrganizationRule.CreateGroups in limited.values)
        }
    }

    @Test fun `guest settings honor supported levels, live changes and sparse admin writes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val labels = GuestSetting.Indicator
            val warning = GuestSetting.DirectWarning
            val queue = fixture("organization-permissions")
            for (level in listOf(215, 216, 347, 348)) {
                server.reply(queue.replace("530", level.toString())); server.reply("{}")
                val policy = client.changes().first().filterIsInstance<Change.Guests>().singleOrNull()
                assertEquals(GuestSetting.entries.filter { level >= it.level }.associateWith { true }, policy?.settings.orEmpty())
                repeat(2) { server.takeRequest() }
                if (level < 348) assertTrue(runCatching { client.setGuestSetting(warning, true) }.exceptionOrNull() is ChatFailure)
            }
            server.reply(queue); server.reply(fixture("guest-settings-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            repeat(3) { server.takeRequest() }
            assertEquals(mapOf(labels to true, warning to true), changes.first().filterIsInstance<Change.Guests>().single().settings)
            assertEquals(mapOf(labels to false, warning to false), changes.last().filterIsInstance<Change.Guests>().single().settings)
            assertTrue(Change.People in changes.last()); assertTrue(Change.OrganizationPermissions in changes.last())
            server.reply(queue.replace("indicator\":true", "indicator\":\"true\"")); server.reply("{}")
            assertEquals(mapOf(warning to true), client.organizationDefaults().permissions?.guests)
            repeat(2) { server.takeRequest() }
            for ((setting, key) in listOf(labels to "enable_guest_user_indicator", warning to "enable_guest_user_dm_warning")) {
                server.reply("""{"result":"success"}""")
                client.setGuestSetting(setting, false)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method); assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("$key=false", request.body!!.utf8())
            }
        }
    }

    @Test fun `public web access requires an advertised server policy and eligible plan`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-permissions")
            suspend fun access(text: String): WebAccess? {
                server.reply(text); server.reply("{}")
                val rules = requireNotNull(client.organizationDefaults().permissions)
                repeat(2) { server.takeRequest() }
                assertEquals(rules.webAccess != null, OrganizationRule.WebChannel in rules.values)
                return rules.webAccess
            }
            for (plan in listOf(1, 3, 4, 10)) assertEquals(WebAccess(true, plan), access(queue.replace("plan_type\":1", "plan_type\":$plan")))
            assertEquals(WebAccess(false, 1), access(queue.replace("spectator_access\":true", "spectator_access\":false")))
            for (bad in listOf("2", "0", "123", "\"1\"")) assertNull(access(queue.replace("plan_type\":1", "plan_type\":$bad")))
            for (bad in listOf("null", "0", "\"true\"")) assertNull(access(queue.replace("spectator_access\":true", "spectator_access\":$bad")))
            assertNull(access(queue.replace("public_streams_enabled\":true", "public_streams_enabled\":false")))
            assertNull(access(queue.replace("web_public_channel_group\":10", "web_public_channel_group\":null")))
        }
    }

    @Test fun `web access reviews archived designations without private subscriptions and changes just one boolean`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val rows = fixture("web-public-channels")
            server.reply(rows)
            assertEquals(listOf(WebPublicChannel(80, "changelog", false), WebPublicChannel(90, "archive", true)), client.webPublicChannels())
            val url = server.takeRequest().url
            assertEquals("/api/v1/streams", url.encodedPath)
            assertEquals(mapOf("include_public" to "true", "include_subscribed" to "false", "exclude_archived" to "false"),
                url.queryParameterNames.associateWith { url.queryParameter(it) })
            for (bad in listOf(rows.replace("id\":90", "id\":80"), rows.replace("invite_only\":false", "invite_only\":true"),
                rows.replace("\"is_archived\":true,", ""), rows.replace("subscribers\":true", "subscribers\":false"),
                rows.replace("public\":true", "public\":\"false\""), rows.replace("id\":90", "id\":\"90\""))) {
                server.reply(bad)
                assertTrue(runCatching { client.webPublicChannels() }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
            }
            for (enabled in listOf(false, true)) {
                server.reply("""{"result":"success"}""")
                client.setWebAccess(enabled)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method); assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("enable_spectator_access=$enabled", request.body!!.utf8())
            }
            server.reply(fixture("channel-creation-queue")); server.reply(fixture("channel-creation-events"))
            server.reply("""{"events":[{"id":3,"type":"realm","op":"update","property":"enable_spectator_access","value":true}]}""")
            server.reply("""{"events":[{"id":4,"type":"realm","op":"update","property":"plan_type","value":2}]}""")
            server.reply("{}")
            val updates = withTimeout(5_000) { client.changes().take(4).toList().drop(1) }
            assertTrue(updates.all { Change.OrganizationPermissions in it })
            val policies = updates.map { it.filterIsInstance<Change.ChannelCreation>().single().policy }
            assertEquals(listOf(false, true, true), policies.map { it.spectators })
            assertEquals(listOf(true, true, false), policies.map { it.webEnabled })
        }
    }

    @Test fun `demo retains web channel designations and the creator grant while access is disabled`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = demo.organizationGrants(emptySet())
        val web = WebPublicChannel(80, "changelog", false)
        assertEquals(listOf(web), demo.webPublicChannels())
        demo.setWebAccess(false)
        assertFalse(OrganizationRule.WebChannel in demo.organizationGrants(emptySet()).choices.editable)
        assertFalse(demo.changes().first().filterIsInstance<Change.ChannelCreation>().single().policy.spectators)
        val input = NewChannel("Public news", access = ChannelAccess.Web)
        assertTrue(runCatching { demo.createChannel(input) }.exceptionOrNull() is ChatFailure)
        demo.archive(web.id, true)
        assertEquals(listOf(web.copy(archived = true)), demo.webPublicChannels())
        demo.setWebAccess(true)
        assertEquals(before, demo.organizationGrants(emptySet()))
        val created = demo.createChannel(input)
        assertTrue(demo.webPublicChannels().any { it.id == created.id })
    }

    @Test fun `waiting period rejects malformed days and writes a single integer including zero`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-permissions")
            for (value in listOf("0", "3", "10", "-1", "null", "2.5", "true", "\"7\"", "2147483648")) {
                server.reply(queue.replace("threshold\":0", "threshold\":$value")); server.reply("{}")
                val rules = requireNotNull(client.organizationDefaults().permissions)
                assertEquals(value.toIntOrNull()?.takeIf { it >= 0 }, rules.waitingDays)
                repeat(2) { server.takeRequest() }
            }
            assertTrue(runCatching { client.setWaitingPeriod(-1) }.exceptionOrNull() is IllegalArgumentException)
            for (days in listOf(3, 10, 0)) {
                server.reply("""{"result":"success"}""")
                client.setWaitingPeriod(days)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("waiting_period_threshold=$days", request.body!!.utf8())
            }
            server.reply(queue); server.reply(fixture("waiting-period-events"))
            server.reply("""{"events":[{"id":2,"type":"realm","op":"update_dict","data":{"waiting_period_threshold":0}}]}""")
            server.reply("{}")
            val updates = withTimeout(5_000) { client.changes().take(3).toList() }
            assertEquals(listOf(0, 3, 0), updates.map { it.filterIsInstance<Change.GroupSettings>().single().waitingDays })
            assertTrue(updates.drop(1).all { Change.OrganizationPermissions in it && Change.Groups in it })
        }
    }

    @Test fun `demo waiting period updates full members and leaves existing grants intact`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val initial = demo.organizationGrants(emptySet())
        val rule = OrganizationRule.PublicChannel
        val full = initial.choices.directory.groups.values.single { it.name == "role:fullmembers" }
        val selection = GroupPermission(emptySet(), setOf(full.id))
        assertFalse(initial.valid(rule, selection))
        demo.setWaitingPeriod(3)
        val after = demo.organizationGrants(emptySet())
        assertEquals(initial.rules.values, after.rules.values)
        assertTrue(after.valid(rule, selection))
        assertFalse(after.choices.directory.allows(selection, 3))
        assertTrue(after.choices.directory.allows(selection, 4))
        assertTrue(after.choices.directory.allows(selection, 1))
        demo.setOrganizationPermission(rule, after.rules.values.getValue(rule), selection)
        demo.setWaitingPeriod(0)
        val restored = demo.organizationGrants(emptySet())
        assertEquals(selection, restored.rules.values[rule])
        assertTrue(restored.choices.directory.allows(selection, 3))
        assertTrue(restored.valid(rule, initial.rules.values.getValue(rule)))
    }

    @Test fun `organization permissions send one guarded field and invalidate on live changes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val old = GroupPermission(emptySet(), setOf(5))
            val next = GroupPermission(setOf(2), setOf(11))
            val rule = OrganizationRule.PublicChannel
            assertTrue(runCatching { client.setOrganizationPermission(rule, old, next) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("organization-permissions"))
            server.reply(fixture("channel-creation-events"))
            server.reply("{}")
            val updates = withTimeout(5000) { client.changes().take(2).toList().last() }
            assertTrue(Change.OrganizationPermissions in updates)
            repeat(3) { server.takeRequest() }
            server.reply("""{"result":"success"}""")
            client.setOrganizationPermission(rule, old, next)
            val request = server.takeRequest()
            assertEquals("PATCH", request.method)
            assertEquals("/api/v1/realm", request.url.encodedPath)
            assertEquals("""can_create_public_channel_group={"old":5,"new":{"direct_members":[2],"direct_subgroups":[11]}}""",
                java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success","ignored_parameters_unsupported":["can_create_public_channel_group"]}""")
            assertTrue(runCatching { client.setOrganizationPermission(rule, next, old) }.exceptionOrNull() is ChatFailure)
            assertTrue(java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8").endsWith("\"new\":5}"))
        }
    }

    @Test fun `demo organization grants flow into channel creation and invite options`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = demo.organizationGrants(emptySet())
        val next = GroupPermission(emptySet(), setOf(8))
        for (rule in listOf(OrganizationRule.PublicChannel, OrganizationRule.InviteLink)) {
            val old = before.rules.values.getValue(rule)
            demo.setOrganizationPermission(rule, old, next)
            assertTrue(runCatching { demo.setOrganizationPermission(rule, old, next) }.exceptionOrNull() is ChatFailure)
        }
        assertEquals(next, demo.changes().first().filterIsInstance<Change.ChannelCreation>().single().policy.public)
        assertEquals(listOf(InviteMethod.Email), demo.inviteOptions().methods)
    }

    @Test fun `deactivation distinguishes absent bounds from null and sends only the reviewed delay`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun policy(queue: String): DeletionPolicy? {
                server.reply(queue); server.reply("{}")
                val data = client.organizationDefaults()
                assertEquals("/api/v1/register", server.takeRequest().url.encodedPath)
                assertEquals("DELETE", server.takeRequest().method)
                return data.deletion
            }
            val queue = fixture("organization-deactivation")
            assertEquals(DeletionPolicy(14, null), policy(queue))
            assertNull(policy(queue.replace("530", "331")))
            assertNull(policy(queue.replace("server_max", "missing")))
            assertNull(policy(queue.replace("14", "\"14\"")))
            assertNull(policy(queue.replace("null", "10")))
            assertEquals(DeletionPolicy(null, 30), policy(queue.replace("null", "30").replace("14", "null")))
            val demo = queue.replace("\"server_max_deactivated_realm_deletion_days\": null", "\"demo_organization_scheduled_deletion_date\": 1797656400")
            assertEquals(DeletionPolicy(null, null, 1797656400L), policy(demo))
            assertNull(policy(demo.replace("1797656400", "null")))
            for (days in listOf(null, 0, 30)) {
                server.reply("""{"result":"success","msg":""}""")
                client.deactivateOrganization(days)
                val request = server.takeRequest()
                assertEquals("POST", request.method); assertEquals("/api/v1/realm/deactivate", request.url.encodedPath)
                assertEquals("deletion_delay_days=$days", request.body!!.utf8())
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["deletion_delay_days"]}""")
            assertEquals(Problem.Server, (runCatching { client.deactivateOrganization(30) }.exceptionOrNull() as ChatFailure).problem)
        }
    }

    @Test fun `organization sign in uses complete versioned maps and refreshes on external provider changes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun methods(queue: String): SignInMethods? {
                server.reply(queue)
                server.reply("{}")
                val result = client.organizationDefaults().signIn
                assertEquals("/api/v1/register", server.takeRequest().url.encodedPath)
                assertEquals("DELETE", server.takeRequest().method)
                return result
            }
            val old = fixture("legacy-sign-in-queue")
            assertEquals(mapOf("Email" to SignInMethod(true, true), "LDAP" to SignInMethod(false, true)), methods(old)?.providers)
            assertNull(methods(old.replace("240", "241")))
            val queue = fixture("organization-privacy-queue")
            assertNull(methods(queue.replace("\"available\":false", "\"available\":\"false\"")))
            val methods = requireNotNull(methods(queue))
            assertEquals(setOf("Email"), methods.enabled)
            assertEquals(SignInMethod(false, false, "SAML isn’t available on this plan."), methods.providers["SAML"])
            server.reply("""{"result":"success"}""")
            client.setSignInMethods(requireNotNull(methods.changes(setOf("GitHub"))))
            val request = server.takeRequest()
            assertEquals("PATCH", request.method)
            assertEquals("/api/v1/realm", request.url.encodedPath)
            assertEquals("""authentication_methods={"Email":false,"GitHub":true,"LDAP":false,"SAML":false}""",
                java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            server.reply(fixture("account-queue"))
            server.reply(fixture("sign-in-events"))
            server.reply("{}")
            val edits = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.SignInMethods in edits)
            assertTrue(edits.none { it is Change.AccountPolicy })
        }
    }

    @Test fun `joining takes both domain and policy events and sends only reviewed changes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("realm-domain-events"))
            server.reply(fixture("joining-events"))
            server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(3).toList() }
            assertTrue(changes.drop(1).all { Change.Joining in it })
            assertTrue(server.takeRequest().body!!.utf8().substringBefore("fetch_event_types").contains("realm_domains"))
            repeat(3) { server.takeRequest() }
            val queue = fixture("organization-privacy-queue")
            server.reply(queue)
            server.reply("{}")
            assertEquals(JoinPolicy(true, EmailRule.NoDisposable), client.organizationDefaults().joining)
            repeat(2) { server.takeRequest() }
            server.reply(queue.replace("\"realm_invite_required\":true", "\"realm_invite_required\":null"))
            server.reply("{}")
            assertNull(client.organizationDefaults().joining)
            repeat(2) { server.takeRequest() }
            val list = fixture("realm-domains")
            server.reply(list)
            assertEquals(listOf(AllowedDomain("example.org", true), AllowedDomain("example.net", false)), client.domains())
            assertEquals("/api/v1/realm/domains", server.takeRequest().url.encodedPath)
            for (bad in listOf("example.net", "example.org/path", "Example.Org", "one..two")) {
                server.reply(list.replace("example.org", bad))
                assertTrue(runCatching { client.domains() }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
            }
            suspend fun verify(change: JoinChange, method: String, path: String, form: String) {
                server.reply(if (change is JoinChange.Add) fixture("realm-domain-created") else """{"result":"success","msg":""}""")
                client.changeJoining(change)
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/realm$path", request.url.encodedPath)
                assertEquals(form, request.body?.utf8().orEmpty())
            }
            val domain = AllowedDomain("example.edu", false)
            verify(JoinChange.Add(domain), "POST", "/domains", "domain=example.edu&allow_subdomains=false")
            verify(JoinChange.Toggle(domain), "PATCH", "/domains/example.edu", "allow_subdomains=true")
            verify(JoinChange.Remove(domain), "DELETE", "/domains/example.edu", "")
            verify(JoinChange.Emails(EmailRule.NoDisposable, EmailRule.Listed), "PATCH", "",
                "emails_restricted_to_domains=true&disallow_disposable_email_addresses=false")
            verify(JoinChange.Emails(EmailRule.Listed, EmailRule.AnyDomain), "PATCH", "", "emails_restricted_to_domains=false")
            verify(JoinChange.Emails(EmailRule.ListedWithFallback, EmailRule.NoDisposable), "PATCH", "", "emails_restricted_to_domains=false")
            verify(JoinChange.Invitation(false), "PATCH", "", "invite_required=false")
            server.registerLevel(client, 62)
            verify(JoinChange.Add(domain), "POST", "/domains", "domain=%22example.edu%22&allow_subdomains=false")
        }
    }

    @Test fun `organization export history preserves prior server records and uses versioned create and delete fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("realm-export-events"))
            server.reply("{}")
            assertTrue(Change.Exports in withTimeout(5_000) { client.changes().take(2).toList().last() })
            assertTrue(server.takeRequest().body!!.utf8().contains("realm_export%22"))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("organization-privacy-queue").replace("\"realm_owner_full_content_access\":false", "\"realm_owner_full_content_access\":true"))
            server.reply("{}")
            val defaults = client.organizationDefaults()
            assertTrue(ExportType.All in defaults.exportChoices(UserRole.Owner))
            assertFalse(ExportType.All in defaults.exportChoices(UserRole.Administrator))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("realm-exports"))
            val rows = client.exports()
            assertEquals(listOf(ExportStatus.PriorServer, ExportStatus.Deleted, ExportStatus.Failed, ExportStatus.Ready), rows.map { it.status })
            assertFalse(rows.toString().contains("storage.example.org"))
            assertEquals("/api/v1/export/realm", server.takeRequest().url.encodedPath)
            suspend fun create(type: ExportType, form: String) {
                server.reply(fixture("realm-export-created"))
                assertEquals(25L, client.startExport(type))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/export/realm", request.url.encodedPath)
                assertEquals(form, request.body?.utf8().orEmpty())
            }
            create(ExportType.All, "export_type=full_without_consent")
            create(ExportType.Consenting, "export_type=full_with_consent")
            create(ExportType.Public, "export_type=public")
            server.reply("""{"result":"success"}""")
            client.deleteExport(24)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/export/realm/24", delete.url.encodedPath)
            server.registerLevel(client, 448)
            server.reply(fixture("realm-exports").replace("\"public\"", "1").replace("\"full_with_consent\"", "2"))
            assertEquals(rows, client.exports())
            server.takeRequest()
            create(ExportType.Consenting, "export_type=2")
            assertTrue(runCatching { client.startExport(ExportType.All) }.exceptionOrNull() is ChatFailure)
            server.registerLevel(client, 303)
            create(ExportType.Public, "")
            assertTrue(runCatching { client.startExport(ExportType.Consenting) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `archive download refreshes the exact ready record and never sends credentials to storage`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 525)
            val list = fixture("realm-exports")
            server.reply(list)
            val ready = client.exports().last()
            server.takeRequest()
            val output = java.io.ByteArrayOutputStream()
            val url = "https://storage.example.org/exports/demo.tar.gz"
            val fresh = list.replace(url, server.url("/archive").toString())
            for (bad in listOf(fresh.replace("\"pending\":false", "\"pending\":true"), fresh.replace("\"id\":24", "\"id\":25"),
                    list.replace(url, "http://user:pass@storage.example.org/archive"), list.replace(url, "file:///archive"))) {
                server.reply(bad)
                assertTrue(runCatching { client.downloadExport(ready, output) { _, _ -> } }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
            }
            assertEquals(0, output.size())
            server.reply(fresh)
            server.reply("archive bytes")
            client.downloadExport(ready, output) { _, _ -> }
            assertNotNull(server.takeRequest().headers["Authorization"])
            val download = server.takeRequest()
            assertEquals("/archive", download.url.encodedPath)
            assertNull(download.headers["Authorization"])
            assertEquals("archive bytes", output.toString())
        }
    }

    @Test fun `admin export consent reads a complete snapshot and reacts to consent events`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("export-consent-events"))
            server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.ExportConsents in changes)
            assertTrue(server.takeRequest().body!!.utf8().contains("realm_export_consent"))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("export-consents"))
            val consent = client.exportConsents()
            assertEquals(6, consent.size)
            assertEquals(ExportConsent(2, true, Setting.EmailAudience.Members), consent.single { it.userId == 2L })
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/v1/export/realm/consents", request.url.encodedPath)
            assertNull(request.url.query)
            server.registerLevel(client, 295)
            val row = """{"user_id":2,"consented":false}"""
            server.reply("""{"export_consents":[$row]}""")
            assertEquals(ExportConsent(2, false, null), client.exportConsents().single())
            server.takeRequest()
            server.reply("""{"export_consents":[$row,$row]}""")
            assertTrue(runCatching { client.exportConsents() }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            server.registerLevel(client, 294)
            assertTrue(runCatching { client.exportConsents() }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `topic moves preserve queue order empty topics and omitted fields without redirecting single edits`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("message-policy-queue"))
            server.reply(fixture("topic-move-events"))
            server.reply("{}")
            val updates = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.History in updates)
            val ids = listOf(109L, 111L, 113L)
            assertEquals(listOf(LinkUpdate(listOf(108L), 20, "One reply"), LinkUpdate(ids, 20, ""),
                LinkUpdate(ids, 30, ""), LinkUpdate(ids, 30, "Mobile review")),
                updates.filterIsInstance<Change.MessageLinks>().single().updates)
            assertEquals(listOf(
                TopicMove(topicKey(20, "Inbox layout"), 20, "", 109, MoveRange.FromHere),
                TopicMove(topicKey(20, ""), 30, "", 113, MoveRange.EntireTopic),
                TopicMove(topicKey(30, ""), 30, "Mobile review", 111, MoveRange.EntireTopic),
            ), updates.filterIsInstance<Change.TopicMoves>().single().moves)
        }
    }

    @Test fun `a changed middle unread invalidates only the affected conversation and channel reviews`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("unread-queue").replace("[101,102]", "[101,102,109]"))
            server.reply("""{"events":[{"id":10,"type":"update_message_flags","flag":"read","op":"add","messages":[102]},
                {"id":11,"type":"update_message_flags","flag":"read","op":"remove","messages":[108],
                 "message_details":{"108":{"type":"stream","stream_id":20,"topic":"Inbox layout"}}}]}""")
            server.reply("{}")
            val (initial, changed) = withTimeout(5_000) { client.changes().take(2).toList() }
            val channel = Channel(20, "design")
            val before = Workspace(screen = Screen.Results(Search("is:unread"), inbox = true), mutesLoaded = true,
                subscriptions = mapOf(20L to Subscription(channel)), unreads = initial.filterIsInstance<Change.Unreads>().single())
            val after = before.copy(unreads = changed.filterIsInstance<Change.Unreads>().single())
            val topic = Feed.Chat(Conversation.Thread(channel, "Inbox layout"))
            val other = Feed.Chat(Conversation.Thread(channel, ""))
            val row = requireNotNull(before.counterRead(topic, 525)).rows.single()
            assertEquals(row.copy(revision = null), after.counterRead(topic, 525)!!.rows.single().copy(revision = null))
            assertNotEquals(before.counterRead(topic, 525), after.counterRead(topic, 525))
            assertNotEquals(before.counterRead(Feed.ChannelHistory(channel), 525), after.counterRead(Feed.ChannelHistory(channel), 525))
            assertEquals(before.counterRead(other, 525), after.counterRead(other, 525))
        }
    }

    @Test fun `editing a mention replaces the affected unread revision without mutating earlier snapshots`() {
        val initial = json.parseToJsonElement(fixture("unread-queue")) as kotlinx.serialization.json.JsonObject
        val index = UnreadIndex(Person(1, "Alex"), initial.getValue("unread_msgs") as kotlinx.serialization.json.JsonObject)
        val before = index.snapshot()
        val event = json.parseToJsonElement("""{"type":"update_message","message_id":102,"flags":["topic_wildcard_mentioned"]}""")
        val after = requireNotNull(index.apply(listOf(event as kotlinx.serialization.json.JsonObject)))
        fun Change.Unreads.topic() = rows.single { it.first == 101L }
        assertEquals(1, before.topic().mentions)
        assertEquals(2, after.topic().mentions)
        assertNotSame(before.topic().revision, after.topic().revision)
        assertSame(before.rows.first { it.first == 99L }.revision, after.rows.first { it.first == 99L }.revision)
    }

    @Test fun `unread queue indexes unpaged conversations and applies moves flags and deletions in order`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("unread-queue"))
            server.reply(fixture("unread-events"))
            server.reply("""{"events":[{"id":18,"type":"update_message_flags","flag":"read","op":"add","all":true,"messages":[]},
                {"id":19,"type":"update_message_flags","flag":"read","op":"remove","messages":[117],"message_details":{"117":{"type":"private","user_ids":[]}}}]}""")
            server.reply("{}")
            val batches = withTimeout(5_000) { client.changes().take(3).toList() }
            val (initial, changed, reset) = batches.map { it.filterIsInstance<Change.Unreads>().single() }
            assertEquals(listOf(MessageUpdate.Flags(setOf(99, 101), MessageUpdate.Flag.Read, true),
                MessageUpdate.Flags(setOf(99, 107, 108), MessageUpdate.Flag.Read, false)),
                batches[1].filterIsInstance<Change.ReadFlags>().single().items)
            assertEquals(listOf(LinkUpdate(listOf(102, 110), 30, "Review"), LinkUpdate(listOf(100, 104), deleted = true),
                LinkUpdate(listOf(105), deleted = true)), batches[1].filterIsInstance<Change.MessageLinks>().single().updates)
            val registration = server.takeRequest().body!!.utf8().substringAfter("fetch_event_types=").substringBefore('&')
            assertTrue(registration.contains("%22message%22"))
            assertTrue(registration.contains("%22update_message_flags%22"))
            val subscriptions = batches.first().filterIsInstance<Change.Subscriptions>().single().items.associateBy { it.channel.id }
            val workspace = Workspace(subscriptions = subscriptions, unreads = initial)
            val inbox = workspace.inbox(client.me)!!
            assertTrue(inbox.incomplete)
            assertEquals(6, inbox.total)
            assertEquals(2, inbox.mentions)
            assertEquals(3, inbox.channels[20L])
            assertEquals(2, inbox.conversations[topicKey(20, "INBOX LAYOUT")]?.count)
            assertEquals(100L, inbox.conversations["dm:1"]?.first)
            assertEquals(105L, inbox.conversations["dm:4,5"]?.first)
            val settings = TopicSettings().apply(listOf(ConfiguredTopic(30, "review", TopicVisibility.Followed)))
            val latest = workspace.copy(unreads = changed, topicSettings = settings).inbox(client.me)!!
            assertEquals(7, latest.total)
            assertEquals(1, latest.mentions)
            assertEquals(2, latest.conversations[topicKey(20, "")]?.count)
            assertEquals(2, latest.conversations[topicKey(30, "Review")]?.count)
            assertEquals(107L, latest.conversations["dm:4,5"]?.first)
            assertEquals(99L, latest.conversations["dm:2"]?.first)
            assertEquals(112L, latest.conversations["dm:2"]?.last)
            assertEquals(2, latest.conversations["dm:2"]?.count)
            assertFalse(reset.incomplete)
            assertEquals("dm:1", reset.rows.single().chat.key)
            assertEquals(117L, reset.rows.single().first)
            server.takeRequest()
            server.takeRequest()
            server.takeRequest()
            server.reply(fixture("members"))
            assertEquals(setOf(2L, 4L), client.peopleById(setOf(2L, 4L)).map { it.id }.toSet())
            assertEquals("[2,4]", server.takeRequest().url.queryParameter("user_ids"))
            server.reply(fixture("members"))
            val users = client.organizationUsersById(setOf(7L, 8L))
            assertEquals("[7,8]", server.takeRequest().url.queryParameter("user_ids"))
            assertEquals(listOf(7L, 8L), users.map { it.person.id })
            assertEquals(UserRole.Bot, users.first().role)
            assertFalse(users.last().active)
        }
    }

    @Test fun `custom emoji snapshots preserve inactive identities and post the selected reaction and status code`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("emoji-queue"))
            server.reply(fixture("emoji-events"))
            server.reply(fixture("emoji-individual"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(3).toList() }
            assertTrue(Change.EmojiPolicy(GroupPermission(emptySet(), setOf(10L))) in batches.first())
            assertTrue(Change.EmojiPolicy(GroupPermission(setOf(2L), setOf(12L))) in batches.last())
            val (initial, latest, incremental) = batches.map { changes ->
                EmojiCatalog(changes.filterIsInstance<Change.EmojiList>().single().items)
            }
            val registration = server.takeRequest().body!!.utf8()
            assertTrue(registration.contains("realm_emoji"))
            assertTrue(registration.contains("individual_emoji_changes"))
            assertEquals("21", incremental.names.getValue("northstar").id)
            assertEquals(1L, incremental.names.getValue("northstar").author)
            assertEquals(2L, incremental.items.getValue("15").author)
            assertNull(initial.items.getValue("14").author)
            assertTrue(incremental.items.getValue("16").inactive)
            assertEquals("/user_avatars/1/emoji/images/new.png", incremental.items.getValue("16").source)
            server.takeRequest()
            server.takeRequest()
            server.takeRequest()
            val star = initial.names.getValue("northstar")
            assertEquals("15", star.id)
            assertEquals("/user_avatars/1/emoji/images/still/shipped.png", initial.names.getValue("shipped").image)
            assertNull(star.copy(source = "//other.example.org/1/emoji/images/star.png").image)
            assertNull(star.copy(source = "/user_avatars/1/emoji/images/../other.png").image)
            assertEquals("https://cdn.example.org/1/emoji/images/star.png", star.copy(source = "https://cdn.example.org/1/emoji/images/star.png").image)
            assertTrue(latest.find(star.emoji)!!.inactive)
            assertEquals("16", latest.names.getValue("northstar").id)
            assertFalse("shipped" in latest.names)
            server.reply("""{"result":"success"}""")
            client.change(101, MessageChange.React(star.emoji, false))
            assertEquals("emoji_name=northstar&emoji_code=15&reaction_type=realm_emoji", server.takeRequest().body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.setStatus(UserStatus("Ready", latest.names.getValue("northstar").emoji))
            assertEquals("status_text=Ready&emoji_name=northstar&emoji_code=16&reaction_type=realm_emoji", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `custom emoji management lists all IDs and sends a single multipart file and a named deletion`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("emoji"))
            val catalog = EmojiCatalog(client.customEmoji())
            assertEquals("/api/v1/realm/emoji", server.takeRequest().url.encodedPath)
            assertEquals("15", catalog.active.single().id)
            assertEquals(2L, catalog.active.single().author)
            assertNull(catalog.items.getValue("14").author)
            assertTrue(catalog.items.getValue("14").inactive)
            server.reply(fixture("profile"))
            assertEquals(UserRole.Owner, client.currentRole())
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            val file = Upload("badge.gif", "image/gif", 6) { "GIF89a".byteInputStream() }
            assertTrue(runCatching { client.uploadEmoji("../bad", file) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.deactivateEmoji("bad?name") }.exceptionOrNull() is IllegalArgumentException)
            server.reply("""{"result":"success"}""")
            client.uploadEmoji("team_badge", file)
            val upload = server.takeRequest()
            assertEquals("POST", upload.method)
            assertEquals("/api/v1/realm/emoji/team_badge", upload.url.encodedPath)
            assertTrue(upload.headers["Content-Type"]!!.startsWith("multipart/form-data;"))
            val body = upload.body!!.utf8()
            assertTrue(body.contains("name=\"filename\"; filename=\"badge.gif\""))
            assertTrue(body.contains("Content-Type: image/gif"))
            assertTrue(body.contains("GIF89a"))
            server.reply("""{"result":"success"}""")
            client.deactivateEmoji("northstar")
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/realm/emoji/northstar", delete.url.encodedPath)
        }
    }

    @Test fun `demo inline emoji retain accessible text and never resolve unknown image paths by name`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val html = client.render("Hello :northstar: `:shipped:` :missing:")
        val body = MessageBody(html)
        assertEquals("Hello :northstar: :shipped: :missing:", body.preview)
        val spans = (body.blocks.single() as Block.Paragraph).spans
        assertEquals(listOf("/user_avatars/1/emoji/images/star.png"), spans.mapNotNull { it.emojiSource })
        val catalog = EmojiCatalog(client.changes().take(1).toList().single().filterIsInstance<Change.EmojiList>().single().items)
        assertNull(catalog.images["https://other.example.org/1/emoji/images/star.png"])
        assertTrue(catalog.images.getValue("/user_avatars/1/emoji/images/old.png").inactive)
        val buffer = java.io.ByteArrayOutputStream()
        client.downloadAvatar(catalog.names.getValue("shipped").image!!, buffer)
        assertTrue(buffer.size() > 0)
        client.deactivateEmoji("northstar")
        assertEquals("<p>:northstar:</p>", client.render(":northstar:"))
        client.uploadEmoji("northstar", Upload("a.png", "image/png", null) { buffer.toByteArray().inputStream() })
        val replacement = EmojiCatalog(client.customEmoji())
        assertTrue(replacement.items.getValue("15").inactive)
        val newImage = replacement.names.getValue("northstar").image!!
        assertNotEquals(catalog.names.getValue("northstar").image, newImage)
        assertTrue(client.render(":northstar:").contains(newImage))
        val copy = java.io.ByteArrayOutputStream()
        client.downloadAvatar(newImage, copy)
        assertArrayEquals(buffer.toByteArray(), copy.toByteArray())
    }

    @Test fun `widgets replay ordered unique events and preserve web keys across duplicate options`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("widgets"))
            val (poll, tasks) = client.messages(Feed.Recent).messages.map { it.widget!! }
            server.takeRequest()
            assertEquals("Lunch?", poll.title)
            assertEquals(listOf(WidgetItem("canned,0", "Garden"), WidgetItem("canned,2", "Cafe", voters = setOf(1L)),
                WidgetItem("1,4", "Beach", voters = setOf(2L))), poll.items)
            assertEquals(5, poll.nextIndex(1))
            assertEquals("Friday", tasks.title)
            assertEquals(listOf(WidgetItem("0,canned", "Cakes", "Pick up"), WidgetItem("2,3", "Music", completed = true)), tasks.items)
            server.reply(fixture("queue"))
            server.reply(fixture("widget-events"))
            server.reply("""{"result":"success"}""")
            assertEquals(setOf(Change.History), withTimeout(5_000) { client.changes().take(2).toList().last() })
            assertTrue(server.takeRequest().body!!.utf8().contains("submessage"))
        }
    }

    @Test fun `submessage writes use signed votes, numeric additions and string toggle keys`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun check(id: Long, action: WidgetAction, expected: String) {
                server.reply("""{"result":"success"}""")
                client.change(id, MessageChange.Interact(action))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/submessage", request.url.encodedPath)
                assertEquals("message_id=$id&msg_type=widget&content=$expected", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            check(601, WidgetAction.Vote("canned,2", false), """{"type":"vote","key":"canned,2","vote":-1}""")
            check(601, WidgetAction.Add(WidgetKind.Poll, 5, "A & B"), """{"type":"new_option","idx":5,"option":"A & B"}""")
            check(601, WidgetAction.Rename(WidgetKind.Poll, "When?"), """{"type":"question","question":"When?"}""")
            check(602, WidgetAction.Strike("2,3"), """{"type":"strike","key":"2,3"}""")
            check(602, WidgetAction.Rename(WidgetKind.Tasks, "Party"), """{"type":"new_task_list_title","title":"Party"}""")
            check(602, WidgetAction.Add(WidgetKind.Tasks, 1, "Drinks", "Tea"),
                """{"type":"new_task","key":1,"task":"Drinks","desc":"Tea","completed":false}""")
        }
    }

    @Test fun `call provider snapshots require unambiguous supported choices and explicit Jitsi settings`() {
        val source = fixture("call-policy")
        fun policy(data: String = source, level: Int = 530) =
            (json.parseToJsonElement(data) as kotlinx.serialization.json.JsonObject).callPolicy(level)
        assertNull(policy(level = 211))
        val initial = requireNotNull(policy(level = 212))
        assertEquals(setOf(null, CallProvider.Jitsi, CallProvider.BigBlueButton), initial.available)
        assertEquals(CallProvider.Jitsi, initial.provider)
        assertNull(initial.customJitsi)
        assertNull(policy(source.replace("\"id\": 4", "\"id\": 1")))
        assertNull(policy(source.replace("\"id\": 1", "\"id\": \"1\"")))
        assertNull(policy(source.replace("jitsi_meet", "unknown")))
        assertNull(policy(source.replace("realm_jitsi_server_url", "missing")))
        assertNull(policy(source.replace("https://", "http://")))
        assertNull(policy(source.replace("provider\": 1", "provider\": 9")))
        val google = source.replace("big_blue_button", "google_meet").replace("\"id\": 4", "\"id\": 9")
        assertFalse(CallProvider.GoogleMeet in requireNotNull(policy(google, 513)).available)
        assertTrue(CallProvider.GoogleMeet in requireNotNull(policy(google, 514)).available)
        assertNull(requireNotNull(policy(source.replace("\"https://meet.example.org\"", "null"))).defaultJitsi)
    }

    @Test fun `legacy Jitsi is read only and only a provider id is sent to older servers`() = runBlocking {
        val source = fixture("call-policy-legacy")
        fun policy(level: Int, body: String = source) = (json.parseToJsonElement(body) as kotlinx.serialization.json.JsonObject).callPolicy(level)
        assertNull(policy(24)); assertNull(policy(212)); assertNull(policy(185, source.replace("https:", "http:")))
        assertNull(policy(185, source.replace("jitsi_server_url", "server_jitsi_server_url")))
        val initial = requireNotNull(policy(25))
        assertEquals(initial, policy(211)); assertFalse(initial.canCustomize)
        assertEquals("https://meet.example.org/legacy", initial.jitsi)
        assertTrue(requireNotNull(policy(185, source.replace("\"${initial.jitsi}\"", "null"))).jitsiUnavailable)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(source); server.reply("{}")
            assertEquals(initial, client.organizationDefaults().calls)
            repeat(2) { server.takeRequest() }
            val off = initial.copy(provider = null)
            assertTrue(runCatching { client.setCallPolicy(off, initial.copy(customJitsi = initial.defaultJitsi)) }.isFailure)
            server.reply("""{"result":"success"}""")
            client.setCallPolicy(off, initial)
            val request = server.takeRequest()
            assertEquals("PATCH", request.method); assertEquals("/api/v1/realm", request.url.encodedPath)
            assertEquals("video_chat_provider=1", request.body!!.utf8())
        }
    }

    @Test fun `call settings write changed fields only and encode the Jitsi default as a JSON string`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("call-policy")); server.reply("{}")
            val initial = requireNotNull(client.organizationDefaults().calls)
            assertEquals("POST", server.takeRequest().method)
            assertEquals("DELETE", server.takeRequest().method)
            suspend fun change(before: CallPolicy, next: CallPolicy): String {
                server.reply("""{"result":"success"}""")
                client.setCallPolicy(before, next)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                return java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8")
            }
            val off = initial.copy(provider = null)
            val custom = initial.copy(customJitsi = "https://video.example.org/team?lang=en&mode=1")
            assertEquals("video_chat_provider=0", change(initial, off))
            assertEquals("video_chat_provider=1&jitsi_server_url=\"${custom.jitsi}\"", change(off, custom))
            assertEquals("jitsi_server_url=\"default\"", change(custom, initial))
            assertEquals("video_chat_provider=4", change(custom, custom.copy(provider = CallProvider.BigBlueButton)))
        }
    }

    @Test fun `demo call settings reconfigure the composer and reject outdated selections`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val initial = requireNotNull(demo.organizationDefaults().calls)
        suspend fun options() = demo.changes().first().filterIsInstance<Change.Calls>().single().options
        val old = requireNotNull(options())
        val off = initial.copy(provider = null)
        demo.setCallPolicy(initial, off)
        assertNull(options())
        assertTrue(runCatching { demo.createCall(old, "", false) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { demo.setCallPolicy(initial, off) }.exceptionOrNull() is ChatFailure)
        demo.setCallPolicy(off, initial.copy(customJitsi = "https://video.example.org"))
        assertTrue(demo.createCall(requireNotNull(options()), "", true).startsWith("https://video.example.org/"))
    }

    @Test fun `calls respect Jitsi overrides, provider changes, OAuth and disabling calls`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("calls-queue"))
            server.reply(fixture("calls-events"))
            server.reply("""{"events":[{"id":3,"type":"has_google_meet_token","value":false}]}""")
            server.reply("""{"events":[{"id":4,"type":"realm","op":"update","property":"video_chat_provider","value":1}]}""")
            server.reply("""{"events":[{"id":5,"type":"realm","op":"update","property":"video_chat_provider","value":0}]}""")
            server.reply("""{"result":"success"}""")
            val events = withTimeout(5_000) { client.changes().take(5).toList() }
            assertEquals(listOf(false, true, false, true, true), events.map { Change.CallSettingsChanged in it })
            val options = events.map { it.filterIsInstance<Change.Calls>().single().options }
            val registration = server.takeRequest().body!!.utf8()
            for (event in callEvents + "video_calls") assertTrue(registration.contains(event))
            repeat(5) { server.takeRequest() }
            val voice = client.createCall(options[0]!!, "", true)
            assertTrue(voice.startsWith("https://meet.example.org/rooms/"))
            assertTrue(voice.endsWith("?lang=en#config.startWithVideoMuted=true"))
            val video = client.createCall(options[3]!!, "", false)
            assertTrue(video.startsWith("https://default.example.org/"))
            assertTrue(video.endsWith("#config.startWithVideoMuted=false"))
            assertEquals(CallProvider.GoogleMeet, options[1]!!.provider)
            assertTrue(options[1]!!.connected)
            assertFalse(options[2]!!.connected)
            assertNull(options[4])
            assertTrue(runCatching { client.createCall(options[2]!!, "", false) }.exceptionOrNull() is ChatFailure)
            assertTrue(runCatching { client.createCall(options[1]!!, "", true) }.exceptionOrNull() is ChatFailure)
            assertEquals(7, server.requestCount)
        }
    }

    @Test fun `call creation only sends provider specific fields and accepts safe join links`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            fun provider(id: Int) = CallSettings(528, id, null, null, true, true, true).options()!!
            for ((id, path, body) in listOf(Triple(3, "zoom", "is_video_call=false"), Triple(5, "zoom", "is_video_call=true"),
                Triple(6, "constructorgroups", ""), Triple(7, "nextcloud_talk", "room_name=Design+%26+QA"),
                Triple(8, "webex", ""), Triple(9, "google_meet", ""))) {
                server.reply(fixture("call-created"))
                assertEquals("https://meet.example.org/join/demo-room", client.createCall(provider(id), "Design & QA", id == 3))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/calls/$path/create", request.url.encodedPath)
                assertEquals(body, request.body?.utf8().orEmpty())
            }
            server.reply(fixture("bigbluebutton-created"))
            assertEquals(server.url("/calls/bigbluebutton/join?bigbluebutton=synthetic").toString(),
                client.createCall(provider(4), "Design & QA", true))
            val request = server.takeRequest()
            assertEquals("GET", request.method)
            assertEquals("/api/v1/calls/bigbluebutton/create", request.url.encodedPath)
            assertEquals("Design & QA", request.url.queryParameter("meeting_name"))
            assertEquals("true", request.url.queryParameter("voice_only"))
            for (url in listOf("//other.example.org/join", "https://user@other.example.org", "javascript:alert(1)")) {
                server.reply("""{"url":"$url"}""")
                assertTrue(runCatching { client.createCall(provider(7), "Name", false) }.exceptionOrNull() is ChatFailure)
            }
            assertNull(CallSettings(513, 9, null, null, true, true, true).options())
            assertFalse(CallSettings(336, 4, null, null, false, false, false).options()!!.voice)
        }
    }

    @Test fun `permalinks look up the current message destination including empty topics`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("linked-message"))
            assertEquals(Conversation.Thread(Channel(60, "support"), ""), client.messageConversation(102))
            val url = server.takeRequest().url
            assertEquals("/api/v1/messages/102", url.encodedPath)
            assertEquals("true", url.queryParameter("allow_empty_topic_name"))
            server.reply(fixture("linked-message"))
            assertTrue(runCatching { client.messageConversation(103) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `profile pictures use the avatar endpoint and fetch public previews without credentials`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val limits = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.AvatarSettings>().single() }
            assertEquals(listOf(Change.AvatarSettings(5, false), Change.AvatarSettings(5, true)), limits)
            repeat(3) { server.takeRequest() }
            server.reply(fixture("avatar"))
            val url = client.setAvatar(byteArrayOf(1, 2, 3))!!
            val post = server.takeRequest()
            assertEquals("POST", post.method)
            assertEquals("/api/v1/users/me/avatar", post.url.encodedPath)
            assertTrue(post.body!!.utf8().contains("name=\"file\"; filename=\"avatar.png\""))
            server.reply("preview")
            val output = java.io.ByteArrayOutputStream()
            client.downloadAvatar(url, output)
            assertEquals("preview", output.toString())
            val preview = server.takeRequest()
            assertEquals("/user_avatars/1/demo.png", preview.url.encodedPath)
            assertNull(preview.headers["Authorization"])
            server.reply(fixture("avatar"))
            client.setAvatar(null)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals(post.url, delete.url)
        }
    }

    @Test fun `bulk unstar keeps empty topic scope across batches and never uses an unrestricted narrow`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            assertTrue(runCatching { client.unstar(StarScope.Account) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("starred-queue"))
            server.reply("{}")
            withTimeout(5_000) { client.changes().first() }
            repeat(2) { server.takeRequest() }
            val first = fixture("flag-batch")
            val last = first.replace("\"found_newest\":false", "\"found_newest\":true")
            server.reply(first)
            server.reply(last)
            server.reply(last)
            client.unstar(StarScope.Topic(Conversation.Thread(Channel(20, "design"), "")))
            client.unstar(StarScope.Account)
            val star = """{"operator":"is","operand":"starred"}"""
            repeat(3) { index ->
                val request = server.takeRequest()
                assertEquals("/api/v1/messages/flags/narrow", request.url.encodedPath)
                val body = java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8").split('&')
                val narrow = if (index == 2) "[$star]" else """[{"operator":"channel","operand":20},{"operator":"topic","operand":""},$star]"""
                assertTrue("narrow=$narrow" in body)
                assertTrue("flag=starred" in body && "op=remove" in body)
                assertTrue((if (index == 1) "anchor=111" else "anchor=oldest") in body)
                assertTrue("include_anchor=${index != 1}" in body)
            }
        }
    }

    @Test fun `demo topic unstar preserves other stars DMs and unread state`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        for (id in listOf(109L, 112L, 113L)) client.change(id, MessageChange.Star(true))
        val unread = client.messages(Feed.Recent).messages.filter { it.unread }
        client.unstar(StarScope.Topic(Conversation.Thread(Channel(20, "design"), "Inbox layout")))
        assertEquals(listOf(110L, 112L), client.messages(StarScope.Account.feed).messages.map { it.id })
        client.unstar(StarScope.Account)
        assertTrue(client.messages(StarScope.Account.feed).messages.isEmpty())
        assertEquals(unread.map { it.id }, client.messages(Feed.Recent).messages.filter { it.unread }.map { it.id })
    }

    @Test fun `queue requests the direct conversation index and never reduces malformed groups to a smaller audience`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("direct-history-queue")); server.reply("{}")
            val history = client.changes().first().filterIsInstance<Change.DirectHistory>().single()
            assertEquals(listOf(DirectEntry(112, setOf(3)), DirectEntry(105, setOf(4, 5)), DirectEntry(65, emptySet())), history.conversations)
            assertTrue(server.takeRequest().body!!.utf8().substringAfter("fetch_event_types").contains("recent_private_conversations"))
            assertEquals("DELETE", server.takeRequest().method)
            val invalid = """[{"max_message_id":7,"user_ids":[2,1]}, {"max_message_id":8,"user_ids":[3,null]},
                {"max_message_id":9,"user_ids":[2,2]}, {"max_message_id":10}]"""
            assertTrue(kotlinx.serialization.json.Json.parseToJsonElement(invalid).let {
                (it as kotlinx.serialization.json.JsonArray).directHistory(1).conversations.isEmpty()
            })
        }
    }

    @Test fun `starred totals use all IDs and replay only new flags and deletions independently of the count preference`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("starred-queue"))
            server.reply(fixture("starred-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(listOf(3, 2), changes.map { it.filterIsInstance<Change.StarCount>().single().count })
            assertEquals(listOf(Setting.Toggle(true), Setting.Toggle(false)), changes.map {
                it.filterIsInstance<Change.Preferences>().single().values[Preference.StarCount]
            })
            assertTrue(server.takeRequest().body!!.utf8().substringAfter("fetch_event_types").contains("starred_messages"))
            repeat(2) { server.takeRequest() }
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.StarCount, Setting.Toggle(true))
            val request = server.takeRequest()
            assertEquals("/api/v1/settings", request.url.encodedPath)
            assertEquals("starred_message_counts=true", request.body!!.utf8())
        }
    }

    @Test fun `notification choices use server sounds, live capabilities and typed account updates`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single() }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Delay(120), initial.values[Preference.EmailDelay])
            assertEquals(Setting.Policy.ExceptFollowed, initial.values[Preference.ResolutionNotices])
            assertEquals(Setting.Policy.Send, initial.values[Preference.AutoFollow])
            assertEquals(Setting.Policy.Start, updates.values[Preference.AutoFollow])
            assertEquals(Setting.Sound("upstairs"), updates.values[Preference.DesktopSound])
            assertTrue("ding" in initial.notifications!!.sounds)
            assertTrue(initial.notifications!!.supports(Preference.Digest))
            assertFalse(updates.notifications!!.supports(Preference.Digest))
            suspend fun check(key: Preference, value: Setting, expected: String) {
                server.reply("""{"result":"success"}""")
                client.setPreference(key, value)
                assertEquals(expected, server.takeRequest().body!!.utf8())
            }
            check(Preference.DesktopSound, Setting.Sound("ding"), "notification_sound=ding")
            check(Preference.ResolutionNotices, Setting.Policy.Never, "resolved_topic_notice_auto_read_policy=never")
            check(Preference.AutoFollow, Setting.Policy.Never, "automatically_follow_topics_policy=4")
            check(Preference.AutoUnmute, Setting.Policy.Participate, "automatically_unmute_topics_in_muted_streams_policy=1")
            check(Preference.FollowMentions, Setting.Toggle(false), "automatically_follow_topics_where_mentioned=false")
            check(Preference.FollowedSound, Setting.Toggle(false), "enable_followed_topic_audible_notifications=false")
            check(Preference.EmailDelay, Setting.Delay(600), "email_notifications_batching_period_seconds=600")
        }
    }

    @Test fun `topic notifications honor independent feature levels even with newer registration fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue").replace("530", "214"))
            server.reply("""{"result":"success"}""")
            val initial = client.changes().first().filterIsInstance<Change.Preferences>().single()
            val state = PreferenceState(initial.values, initial.notifications, initial.featureLevel)
            assertFalse(state.copy(featureLevel = 188).available(Preference.FollowedSound))
            assertTrue(state.available(Preference.FollowedPush))
            assertTrue(state.available(Preference.AutoUnmute))
            assertFalse(state.available(Preference.FollowMentions))
            assertTrue(state.copy(featureLevel = 235).available(Preference.FollowMentions))
            assertFalse(state.copy(featureLevel = 384).available(Preference.ResolutionNotices))
            assertTrue(state.copy(featureLevel = 385).available(Preference.ResolutionNotices))
            val requests = server.requestCount
            val failure = runCatching { client.setPreference(Preference.FollowMentions, Setting.Toggle(true)) }.exceptionOrNull()
            assertTrue(failure is ChatFailure && failure.problem == Problem.Forbidden)
            assertEquals(requests, server.requestCount)
        }
    }

    @Test fun `emoji themes use advertised registration keys, live updates and a plain string patch`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single() }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.EmojiSet.entries.toList(), initial.emojiChoices)
            assertEquals(Setting.EmojiSet.Google, initial.values[Preference.EmojiSet])
            assertEquals(Setting.EmojiSet.Text, updates.values[Preference.EmojiSet])
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.EmojiSet, Setting.EmojiSet.Twitter)
            assertEquals("emojiset=twitter", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `a string cannot enable profile zone suggestions`() {
        val data = json.parseToJsonElement("""{"web_suggest_update_timezone":"true"}""") as kotlinx.serialization.json.JsonObject
        assertNull(data.preferences(canSummarize = false)[Preference.SuggestZone])
    }

    @Test fun `profile zones, clock and reaction preferences sync independently and use plain IANA names`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.TimeZone("Europe/London"), initial[Preference.ProfileZone])
            assertEquals(Setting.Toggle(false), initial[Preference.Clock24])
            assertEquals(Setting.Toggle(true), initial[Preference.SuggestZone])
            assertEquals(Setting.TimeZone("Asia/Kolkata"), updates[Preference.ProfileZone])
            assertEquals(Setting.Toggle(true), updates[Preference.Clock24])
            assertEquals(Setting.Toggle(false), updates[Preference.SuggestZone])
            assertEquals(Setting.Toggle(false), initial[Preference.ReactionNames])
            assertEquals(Setting.Toggle(true), updates[Preference.ReactionNames])
            assertEquals(Setting.Toggle(false), initial[Preference.Emoticons])
            assertEquals(Setting.Toggle(true), updates[Preference.Emoticons])
            assertEquals(Setting.Toggle(false), initial[Preference.EnterSends])
            assertEquals(Setting.Toggle(true), updates[Preference.EnterSends])
            assertEquals(Setting.Toggle(true), initial[Preference.GoToSent])
            assertEquals(Setting.Toggle(false), updates[Preference.GoToSent])
            for ((key, expected) in mapOf(Preference.ProfileZone to "timezone=Asia%2FKolkata",
                Preference.ReactionNames to "display_emoji_reaction_users=true",
                Preference.Emoticons to "translate_emoticons=true",
                Preference.EnterSends to "enter_sends=true",
                Preference.GoToSent to "web_navigate_to_sent_message=false",
                Preference.Clock24 to "twenty_four_hour_time=true", Preference.SuggestZone to "web_suggest_update_timezone=false")) {
                server.reply("""{"result":"success"}""")
                client.setPreference(key, updates.getValue(key))
                assertEquals(expected, server.takeRequest().body!!.utf8())
            }
        }
    }

    @Test fun `admin deactivation distinguishes omitted and empty email comments, sends deletion flags only in query and reactivates by ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val success = """{"result":"success"}"""
            val delete = UserMutation.Deactivate("Thanks & goodbye", setOf(UserDeletion.Profile, UserDeletion.DirectMessages))
            assertTrue(runCatching { client.updateUser(3, delete) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("account-queue"))
            server.reply(success)
            withTimeout(5_000) { client.changes().take(1).toList() }
            repeat(2) { server.takeRequest() }
            for (comment in listOf(null, "")) {
                server.reply(success)
                client.updateUser(3, UserMutation.Deactivate(comment))
                val request = server.takeRequest()
                assertEquals("DELETE", request.method)
                assertEquals("/api/v1/users/3", request.url.encodedPath)
                assertNull(request.url.query)
                assertEquals(if (comment == null) "" else "deactivation_notification_comment=", request.body?.utf8().orEmpty())
            }
            server.reply(success)
            client.updateUser(3, delete)
            val request = server.takeRequest()
            assertEquals("deactivation_notification_comment=Thanks+%26+goodbye", request.body!!.utf8())
            assertEquals(setOf("actions"), request.url.queryParameterNames)
            assertEquals(json.parseToJsonElement("""{"delete_profile":true,"delete_public_channel_messages":false,"delete_private_channel_messages":false,"delete_direct_messages":true}"""),
                json.parseToJsonElement(request.url.queryParameter("actions")!!))
            server.reply(success)
            client.updateUser(3, UserMutation.Reactivate)
            val restore = server.takeRequest()
            assertEquals("POST", restore.method)
            assertEquals("/api/v1/users/3/reactivate", restore.url.encodedPath)
            assertEquals(0L, restore.bodySize)
            server.reply("""{"result":"success","ignored_parameters_unsupported":["actions"]}""")
            val failure = runCatching { client.updateUser(3, delete) }.exceptionOrNull() as ChatFailure
            assertEquals(Problem.PartialDeactivation, failure.problem)
        }
    }

    @Test fun `demo deactivation preserves memberships but permanently removes only selected user data`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val subscriptions = client.userChannels(3).map { it.id }
        client.updateUser(3, UserMutation.Deactivate(delete = setOf(UserDeletion.DirectMessages, UserDeletion.Profile)))
        assertFalse(client.profile(3).active)
        assertFalse(client.people().any { it.id == 3L })
        client.updateUser(3, UserMutation.Reactivate)
        assertTrue(client.profile(3).active)
        assertEquals("Deleted user", client.profile(3).person.name)
        assertEquals(subscriptions, client.userChannels(3).map { it.id })
        val remaining = client.messages(Feed.Recent).messages
        assertFalse(remaining.any { it.id == 112L })
        assertTrue(remaining.any { it.id == 107L })
        assertTrue(remaining.any { it.id == 105L })
        assertTrue(runCatching { client.updateUser(1, UserMutation.Deactivate()) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `administrator edits send a single name or numeric role to the selected ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for ((mutation, form) in listOf(UserMutation.Rename("Sam & Jo") to "full_name=Sam+%26+Jo",
                UserMutation.ChangeRole(UserRole.Owner) to "role=100", UserMutation.ChangeRole(UserRole.Administrator) to "role=200",
                UserMutation.ChangeRole(UserRole.Moderator) to "role=300", UserMutation.ChangeRole(UserRole.Member) to "role=400",
                UserMutation.ChangeRole(UserRole.Guest) to "role=600")) {
                server.reply("""{"result":"success"}""")
                client.updateUser(4, mutation)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/users/4", request.url.encodedPath)
                assertEquals(form, request.body!!.utf8())
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["role"]}""")
            assertTrue(runCatching { client.updateUser(4, UserMutation.ChangeRole(UserRole.Member)) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `demo administrator edits retain delivery addresses, DM identities and reflect owner permissions`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = client.profile(3)
        client.updateUser(3, UserMutation.Rename("River Stone"))
        assertEquals(before.email, client.profile(3).email)
        val chat = client.messages(Feed.Recent).messages.first { it.conversation.key == "dm:3" }.conversation
        assertEquals("River Stone", chat.title)
        client.updateUser(3, UserMutation.ChangeRole(UserRole.Owner))
        client.updateUser(1, UserMutation.ChangeRole(UserRole.Member))
        assertEquals(setOf(3L), client.groups().single { it.name == "role:owners" }.members)
        assertFalse(client.folderAdmin())
        assertTrue(runCatching { client.updateUser(3, UserMutation.Rename("Test")) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `bot keys are fetched and rotated at separate endpoints with no secrets in URLs or object descriptions`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for (rotate in listOf(false, true)) {
                server.reply(fixture("bot-key"))
                val key = client.botKey(7, rotate)
                assertTrue(key.value.isNotBlank())
                assertFalse(key.value in key.toString())
                val request = server.takeRequest()
                assertEquals(if (rotate) "POST" else "GET", request.method)
                assertEquals("/api/v1/bots/7/api_key" + if (rotate) "/regenerate" else "", request.url.encodedPath)
                assertNull(request.url.query)
                assertEquals(0L, request.bodySize)
            }
            for (bad in listOf("null", "123", "\"\"", "\"invalid value\"")) {
                server.reply("""{"result":"success","api_key":$bad}""")
                assertTrue(runCatching { client.botKey(7, false) }.exceptionOrNull() is ChatFailure)
            }
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val old = demo.botKey(7, false)
        val next = demo.botKey(7, true)
        assertTrue(old.value != next.value && next.value == demo.botKey(7, false).value)
    }

    @Test fun `integration catalog limits channels and URL generation encodes events, branches, mappings and legacy options locally`() = runBlocking {
        val bot = OrganizationUser(Person(7, "Build"), UserRole.Bot, true, botOwner = 1, botKind = BotKind.Incoming)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("integration-queue"))
            server.reply("""{"result":"success"}""")
            val catalog = client.integrations(bot)
            assertEquals(listOf(20L, 10L), catalog.channels.map { it.channel.id })
            assertEquals(TopicPolicy.RequireName, catalog.channels.first().topics)
            assertEquals(TopicPolicy.GeneralOnly, catalog.channels.last().topics)
            val request = server.takeRequest()
            assertTrue(request.body!!.utf8().contains("realm_incoming_webhook_bots"))
            assertEquals("queue_id=integrations", server.takeRequest().body!!.utf8())
            val git = IntegrationForm(catalog.items.single { it.name == "github" })
            val form = git.destination(catalog.channels.first()).copy(mode = IntegrationTopic.Single, topic = "PR + & #1", events = setOf("push", "issues"))
                .value("branches", "main, release/x").value("include_emoji_indicators", "false").value("ignore_private_repositories", "true")
            assertTrue(form.valid(catalog))
            server.reply(fixture("bot-key"))
            val url = client.integrationUrl(7, form).toHttpUrl()
            assertEquals("/api/v1/bots/7/api_key", server.takeRequest().url.encodedPath)
            assertEquals(4, server.requestCount)
            assertEquals("https", url.scheme)
            assertEquals("office.example.org", url.host)
            assertEquals("/api/v1/external/github", url.encodedPath)
            assertTrue(url.queryParameter("api_key") == "synthetic-bot-credential")
            assertEquals("20", url.queryParameter("stream"))
            assertEquals("PR + & #1", url.queryParameter("topic"))
            assertEquals("main,release/x", url.queryParameter("branches"))
            assertEquals("false", url.queryParameter("include_emoji_indicators"))
            assertEquals("true", url.queryParameter("ignore_private_repositories"))
            assertEquals("""["issues","push"]""", url.queryParameter("only_events"))
            fun IntegrationForm.link() = url("https://example.org", BotKey("synthetic-only")).toHttpUrl()
            assertEquals(setOf("api_key", "include_emoji_indicators"), git.link().queryParameterNames)
            assertEquals("", git.destination(catalog.channels.last()).link().queryParameter("topic"))
            val slack = IntegrationForm(catalog.items.single { it.name == "slack" })
            val mapping = slack.destination(null, map = true)
            assertFalse(mapping.valid(catalog))
            val mapped = mapping.copy(topic = "Updates").link()
            assertNull(mapped.queryParameter("stream"))
            assertEquals("channels", mapped.queryParameter("mapping"))
            val topics = slack.destination(catalog.channels.first()).copy(mode = IntegrationTopic.SlackChannels).link()
            assertEquals("1", topics.queryParameter("channels_map_to_topics"))
            assertNull(topics.queryParameter("topic"))
            val dbt = IntegrationForm(catalog.items.single { it.name == "dbt" })
            val address = "https://example.org/a?b=c&api_key=ignored"
            val legacy = dbt.value("access_url", address).link()
            assertEquals(address, legacy.queryParameter("access_url"))
            assertEquals(1, legacy.queryParameterValues("api_key").size)
        }
    }

    @Test fun `embedded service reads match a single installed service and release every temporary queue`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val data = fixture("embedded-bot-queue")
            val success = """{"result":"success"}"""
            suspend fun snapshot(body: String, id: Long = 10): EmbeddedSnapshot? {
                server.reply(body)
                server.reply(success)
                try { return client.embeddedBot(id) } finally {
                    val register = server.takeRequest()
                    assertEquals("/api/v1/register", register.url.encodedPath)
                    assertEquals("""event_types=[]&fetch_event_types=["realm_bot","realm_embedded_bots"]""",
                        java.net.URLDecoder.decode(register.body!!.utf8(), "UTF-8"))
                    val release = server.takeRequest()
                    assertEquals("DELETE", release.method)
                    assertEquals("/api/v1/events", release.url.encodedPath)
                    assertEquals("queue_id=embedded", release.body!!.utf8())
                }
            }
            val before = requireNotNull(snapshot(data))
            assertEquals("giphy", before.options.name)
            assertEquals(listOf("key"), before.options.fields)
            assertFalse("synthetic" in before.toString() || "giphy" in before.options.toString())
            assertNull(snapshot(data, 7))
            assertNull(snapshot(data.replace("\"key\":\"synthetic-template\"", "")))
            val extra = data.replace("\"synthetic-installed\"", "\"synthetic-installed\",\"legacy\":\"unused\"")
            assertEquals(listOf("key"), snapshot(extra)?.options?.fields)
            val expanded = extra.replace("\"synthetic-template\"", "\"synthetic-template\",\"language\":\"en\"")
            assertEquals(listOf("key", "language"), snapshot(expanded)?.options?.fields)
            assertNull(snapshot(data.replace("realm_embedded_bots", "missing")))
            assertNull(snapshot(data.replace("\"name\":\"converter\"", "\"name\":\"giphy\"")))
            assertNull(snapshot(data.replace("\"service_name\":\"giphy\"", "\"service_name\":\"unknown\"")))
            for (bad in listOf(data.replace("\"user_id\":7", "\"user_id\":10"), data.replace("\"user_id\":10", "\"user_id\":99"),
                data.replace("\"synthetic-installed\"", "123"), data.replace("\"synthetic-template\"", "[]"),
                data.replace("[{\"service_name\"", "[{}, {\"service_name\""), data.replace("\"service_name\"", "\"base_url\""))) {
                assertTrue(runCatching { snapshot(bad) }.exceptionOrNull() is ChatFailure)
            }
            val count = server.requestCount
            assertTrue(runCatching { client.updateEmbeddedBot(before, "unknown", "never") }.exceptionOrNull() is ChatFailure)
            assertEquals(count, server.requestCount)
            for (value in listOf("  a&é+\"b  ", "")) {
                server.reply(success)
                client.updateEmbeddedBot(before, "key", value)
                val patch = server.takeRequest()
                assertEquals("PATCH", patch.method)
                assertEquals("/api/v1/bots/10", patch.url.encodedPath)
                assertNull(patch.url.query)
                assertTrue(java.net.URLDecoder.decode(patch.body!!.utf8(), "UTF-8") == "config_data=" + json.encodeToString(mapOf("key" to value)))
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["config_data"]}""")
            assertTrue(runCatching { client.updateEmbeddedBot(before, "key", "value") }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `embedded settings stay out of foreground registration and service events are reduced to IDs`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply("""{"queue_id":"events","last_event_id":-1,"zulip_feature_level":524}""")
            server.reply(fixture("embedded-bot-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            val fetch = server.takeRequest().body!!.utf8().substringAfter("fetch_event_types=").substringBefore('&')
            assertFalse("realm_bot" in fetch || "realm_embedded_bots" in fetch)
            assertEquals(setOf(Change.BotService(10), Change.AccountKinds(mapOf(10L to AccountKind.Bot))), changes.last())
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = requireNotNull(demo.embeddedBot(10))
        demo.updateEmbeddedBot(before, "key", "synthetic-replacement")
        assertNotSame(before, demo.embeddedBot(10))
        assertTrue(runCatching { demo.updateEmbeddedBot(before, "key", "stale") }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { demo.embeddedBot(7) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `webhook snapshots release queues even on failure and updates preserve legacy request formats`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val success = """{"result":"success"}"""
            server.reply(fixture("webhook-queue"))
            server.reply(success)
            val service = client.webhook(10)
            assertTrue(service.token == "synthetic-only")
            assertEquals(WebhookFormat.Slack, service.config.format)
            assertEquals("https://example.org/hook?room=demo", service.config.url)
            val register = server.takeRequest()
            assertEquals("/api/v1/register", register.url.encodedPath)
            assertTrue(register.body!!.utf8().contains("fetch_event_types=%5B%22realm_bot%22%5D"))
            val release = server.takeRequest()
            assertEquals("DELETE", release.method)
            assertEquals("queue_id=webhooks", release.body!!.utf8())
            server.reply(fixture("webhook-queue"))
            server.reply(success)
            val services = client.webhooks(setOf(10L, 11L))
            assertTrue(services.getValue(10).token == service.token && services.getValue(11).token == "another-synthetic-token")
            assertEquals("POST", server.takeRequest().method)
            assertEquals("DELETE", server.takeRequest().method)
            for (bad in listOf(fixture("webhook-queue").replace("\"interface\":2", "\"interface\":9"),
                fixture("webhook-queue").replace("\"user_id\":10", "\"user_id\":12"))) {
                server.reply(bad)
                server.reply(success)
                assertTrue(runCatching { client.webhook(10) }.exceptionOrNull() is ChatFailure)
                server.takeRequest()
                assertEquals("DELETE", server.takeRequest().method)
            }
            val change = BotEdit.Webhook(service.config, service.config.copy(url = "https://example.org/new"))
            suspend fun edit(input: BotEdit.Webhook): String {
                server.reply(success)
                client.updateUser(10, input)
                val patch = server.takeRequest()
                assertEquals("PATCH", patch.method)
                assertEquals("/api/v1/bots/10", patch.url.encodedPath)
                assertNull(patch.url.query)
                return java.net.URLDecoder.decode(patch.body!!.utf8(), "UTF-8")
            }
            assertEquals("service_payload_url=\"https://example.org/new\"&service_interface=2", edit(change))
            server.reply("""{"queue_id":"events","last_event_id":-1,"zulip_feature_level":524}""")
            server.reply(fixture("webhook-events"))
            server.reply(fixture("bot-ownership-events"))
            server.reply(success)
            val batches = withTimeout(5_000) { client.changes().take(3).toList() }
            assertTrue("realm_bot%22" in server.takeRequest().body!!.utf8())
            server.takeRequest()
            server.takeRequest()
            server.takeRequest()
            assertEquals(setOf(Change.BotService(10), Change.AccountKinds(mapOf(10L to AccountKind.Bot))), batches[1])
            assertEquals(setOf(Change.People), batches.last())
            assertEquals("service_payload_url=\"https://example.org/new\"", edit(change))
            assertEquals("service_interface=1", edit(BotEdit.Webhook(service.config, service.config.copy(format = WebhookFormat.Zulip))))
        }
    }

    @Test fun `bot creation encodes only outgoing webhook URLs as JSON and returns the new ID`() = runBlocking {
        val input = NewBot("Release CI", "ci+run", BotKind.Outgoing, "https://example.org/run?a=b&c=d")
        MockWebServer().use { server ->
            val client = server.login()
            for ((bot, type) in listOf(input.copy(kind = BotKind.Generic) to 1, input.copy(kind = BotKind.Incoming) to 2,
                input to 3, input.copy(format = WebhookFormat.Slack) to 3)) {
                server.reply(fixture("bot-created"))
                assertEquals(10L, client.createBot(bot))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/bots", request.url.encodedPath)
                assertNull(request.url.query)
                val fields = request.body!!.utf8().split('&').associate { field ->
                    field.substringBefore('=') to java.net.URLDecoder.decode(field.substringAfter('='), "UTF-8")
                }
                val expected = mutableMapOf("full_name" to "Release CI", "short_name" to "ci+run", "bot_type" to type.toString())
                if (type == 3) {
                    expected["payload_url"] = "\"https://example.org/run?a=b&c=d\""
                    expected["interface_type"] = if (bot.format == WebhookFormat.Slack) "2" else "1"
                }
                assertEquals(expected, fields)
            }
            for (bad in listOf("""{"result":"success"}""", """{"result":"success","user_id":10,"ignored_parameters_unsupported":["bot_type"]}""")) {
                server.reply(bad)
                assertTrue(runCatching { client.createBot(input) }.exceptionOrNull() is ChatFailure)
            }
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val id = demo.createBot(input)
        val bot = demo.organizationUsers().single { it.person.id == id }
        assertEquals(BotKind.Outgoing, bot.botKind)
        assertEquals(1L, bot.botOwner)
        assertEquals("ci+run-bot@demo.example.org", bot.botEmail)
        val service = demo.webhook(id)
        val next = input.webhook.copy(format = WebhookFormat.Slack)
        demo.updateUser(id, BotEdit.Webhook(input.webhook, next))
        assertEquals(next, demo.webhook(id).config)
        assertTrue(service.token == demo.webhook(id).token)
        assertTrue(runCatching { demo.createBot(input.copy(name = "Another bot")) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { demo.createBot(input.copy(username = "other")) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `bot pictures use a single multipart patch and show up in the directory and profile`() = runBlocking {
        val picture = BotEdit.Picture("synthetic-image".toByteArray())
        MockWebServer().use { server ->
            val client = server.login()
            server.reply("""{"result":"success"}""")
            client.updateUser(7, picture)
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/v1/bots/7", patch.url.encodedPath)
            assertTrue(patch.headers["Content-Type"]!!.startsWith("multipart/form-data;"))
            val body = patch.body!!.utf8()
            assertEquals(1, Regex("Content-Disposition:").findAll(body).count())
            assertTrue("name=\"file\"; filename=\"avatar.png\"" in body && "image/png" in body && "synthetic-image" in body)
            server.reply(fixture("bot-avatar"))
            assertEquals("/user_avatars/7/bot.png?v=2", client.organizationUsers().single().botAvatar)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        demo.updateUser(7, picture)
        val url = requireNotNull(demo.organizationUsers().single { it.person.id == 7L }.botAvatar)
        assertEquals(url, demo.profile(7).avatar)
        assertNull(demo.profile(1).avatar)
        val out = java.io.ByteArrayOutputStream()
        demo.downloadAvatar(url, out)
        assertArrayEquals(picture.png, out.toByteArray())
    }

    @Test fun `edits send just one property to the bot endpoint and preserve its key and bot identity`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val original = demo.botKey(7, false)
        val owner = demo.organizationUsers().single { it.person.id == 2L }
        MockWebServer().use { server ->
            val client = server.login()
            for ((edit, expected) in listOf(
                BotEdit.Name("Builds") to "full_name=Builds",
                BotEdit.Address("ci+build", "demo.example.org") to "short_name=ci%2Bbuild",
                BotEdit.Role(UserRole.Moderator) to "role=300",
                BotEdit.Owner(owner) to "bot_owner_id=2",
            )) {
                server.reply("""{"result":"success"}""")
                client.updateUser(7, edit)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/bots/7", request.url.encodedPath)
                assertEquals(expected, request.body!!.utf8())
                demo.updateUser(7, edit)
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["short_name"]}""")
            assertTrue(runCatching { client.updateUser(7, BotEdit.Address("ignored", "demo.example.org")) }.exceptionOrNull() is ChatFailure)
        }
        val bot = demo.organizationUsers().single { it.person.id == 7L }
        assertEquals("Builds", bot.person.name)
        assertEquals(UserRole.Bot, bot.role)
        assertEquals(UserRole.Moderator, bot.botRole)
        assertEquals(2L, bot.botOwner)
        assertEquals("ci+build-bot@demo.example.org", bot.botEmail)
        assertEquals(bot.botEmail, demo.profile(7).email)
        assertTrue(original.value == demo.botKey(7, false).value)
    }

    @Test fun `bot access uses distinct deletion and restoration routes and receives current group policy`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val success = """{"result":"success"}"""
            server.reply(fixture("bot-queue"))
            server.reply(fixture("bot-events"))
            server.reply(success)
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
            repeat(3) { server.takeRequest() }
            fun group(id: Long) = GroupPermission(emptySet(), setOf(id))
            assertTrue(Change.UserPolicy(516, bots = BotPolicy(group(10), GroupPermission(setOf(3), setOf(11)), domain = "demo.example.org")) in initial)
            assertTrue(Change.UserPolicy(516, bots = BotPolicy(group(8), group(12), domain = "demo.example.org")) in updates)
            assertTrue(Change.People in updates)
            server.reply(success)
            client.updateUser(7, UserMutation.DeactivateBot)
            val deactivate = server.takeRequest()
            assertEquals("DELETE", deactivate.method)
            assertEquals("/api/v1/bots/7", deactivate.url.encodedPath)
            assertNull(deactivate.url.query)
            assertEquals(0L, deactivate.bodySize)
            server.reply(success)
            client.updateUser(9, UserMutation.ReactivateBot(BotOwnerState.Transfer))
            val restore = server.takeRequest()
            assertEquals("POST", restore.method)
            assertEquals("/api/v1/users/9/reactivate", restore.url.encodedPath)
            assertEquals(0L, restore.bodySize)
        }
    }

    @Test fun `demo restores an inactive owner's bot to its new owner and keeps it disabled after restoring the person`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun bot() = client.organizationUsers().single { it.person.id == 9L }
        client.updateUser(9, UserMutation.ReactivateBot(BotOwnerState.Transfer))
        assertTrue(bot().active)
        assertEquals(1L, bot().botOwner)
        client.updateUser(9, UserMutation.DeactivateBot)
        assertFalse(bot().active)
        client.updateUser(8, UserMutation.Reactivate)
        assertFalse(bot().active)
        client.updateUser(9, UserMutation.ReactivateBot(BotOwnerState.Unchanged))
        assertEquals(1L, bot().botOwner)
        assertTrue(runCatching { client.updateUser(2, UserMutation.DeactivateBot) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `organization directory keeps inactive people separate from recipients and identifies owned bots`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("members"))
            server.reply(fixture("members"))
            val users = client.organizationUsers()
            assertEquals("/api/v1/users", server.takeRequest().url.encodedPath)
            val panel = UsersPanel(users)
            fun find(filter: UserFilter, text: String) = panel.matching(filter, false, text, client.me.id, emptySet())
            assertEquals("maya@example.org", find(UserFilter.Active, "MAYA@").single().visibleEmail)
            assertNull(find(UserFilter.Active, "#6").single().visibleEmail)
            assertTrue(find(UserFilter.Active, "@demo.example.org").isEmpty())
            assertEquals(11L, find(UserFilter.Imported, "dani@").single().person.id)
            assertTrue(find(UserFilter.Members, "#11").isEmpty())
            assertEquals(UserRole.Administrator, users.single { it.person.id == 5L }.role)
            val incoming = users.single { it.role == UserRole.Bot && it.active && it.person.id == 7L }
            assertEquals(BotKind.Embedded, users.single { it.person.id == 10L }.botKind)
            assertEquals(1L, incoming.botOwner)
            assertEquals(BotKind.Incoming, incoming.botKind)
            assertEquals(8L, users.single { !it.active && it.role != UserRole.Bot }.person.id)
            assertFalse(client.people().any { it.id == 8L })
            val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
            assertEquals(users, demo.organizationUsers())
            for (row in users) {
                val card = demo.profile(row.person.id)
                assertEquals(row.role, card.role)
                assertEquals(row.active, card.active)
                assertEquals(row.imported, card.imported)
                if (row.accountKind == AccountKind.Human) assertEquals(row.visibleEmail, card.email)
            }
        }
    }

    @Test fun `bot directory separates legacy system omitted and inaccessible owners and unknown values`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("bot-directory"))
            val panel = UsersPanel(client.organizationUsers())
            assertEquals("/api/v1/users", server.takeRequest().url.encodedPath)
            fun ids(owner: ProfileOwner.Identity? = null, kind: BotKind? = null, role: UserRole? = null) =
                panel.matching(UserListing(DirectoryLink.Bots, botOwner = owner, botKind = kind, botRole = role),
                    client.me.id, emptySet()).map { it.person.id }
            assertEquals(listOf(21L), ids(ProfileOwner.Assigned(1), BotKind.Outgoing, UserRole.Moderator))
            assertEquals(listOf(22L), ids(ProfileOwner.None))
            assertEquals(listOf(23L), ids(ProfileOwner.System))
            assertEquals(listOf(24L, 25L), ids(ProfileOwner.Unavailable))
            assertTrue(ids(ProfileOwner.Assigned(89)).isEmpty())
            assertEquals(listOf(24L, 26L), ids(kind = BotKind.Unknown, role = UserRole.Unknown))
            assertEquals(listOf(22L, 23L, 25L), ids(role = UserRole.Member))
        }
    }

    @Test fun `self deactivation distinguishes the last owner from the last user and requires explicit success`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val refusal = fixture("last-owner")
            for ((body, expected) in listOf(refusal to Problem.LastOwner, refusal.replace("true", "false") to Problem.LastUser,
                refusal.replace("CANNOT_DEACTIVATE_LAST_USER", "UNKNOWN") to Problem.Server)) {
                server.enqueue(MockResponse.Builder().code(400).body(body).build())
                val failure = runCatching { client.deactivateSelf() }.exceptionOrNull() as ChatFailure
                assertEquals(expected, failure.problem)
            }
            server.reply("{}")
            assertTrue(runCatching { client.deactivateSelf() }.exceptionOrNull() is ChatFailure)
            server.reply("""{"result":"success","msg":""}""")
            client.deactivateSelf()
            repeat(5) {
                val request = server.takeRequest()
                assertEquals("DELETE", request.method)
                assertEquals("/api/v1/users/me", request.url.encodedPath)
                assertEquals(0L, request.bodySize)
                assertNull(request.url.query)
            }
        }
    }

    @Test fun `account rules follow organization and server restrictions and ignore unrelated renames`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("account-queue"))
            server.reply(fixture("account-events"))
            server.reply("""{"result":"success"}""")
            val (initial, edits) = withTimeout(5_000) { client.changes().take(2).toList() }
            val rules = AccountRules(false, true, true, 10, 128, "12.0", 510, passwordLogin = true)
            assertTrue(Change.AccountPolicy(rules) in initial)
            assertTrue(Change.UserPolicy(510, GroupPermission(emptySet(), setOf(10L))) in initial)
            assertTrue(Change.UserPolicy(510, GroupPermission(setOf(2L), setOf(11L))) in edits)
            assertTrue(Change.AvatarSettings(5, true) in initial)
            assertTrue(Change.AccountPolicy(rules.copy(nameRestricted = true, emailRestricted = false, password = false, passwordLogin = false)) in edits)
            assertEquals(Change.OwnName("Alex & Sam"), edits.filterIsInstance<Change.OwnName>().single())
            assertTrue(Change.AccountChanged in edits)
        }
    }

    @Test fun `LDAP still allows password verification when local password changes are disabled`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("account-queue"))
            server.reply(fixture("account-events").replace("\"Email\":", "\"LDAP\":{\"enabled\":true,\"available\":true},\"Email\":"))
            server.reply("""{"result":"success"}""")
            val edits = withTimeout(5_000) { client.changes().take(2).toList().last() }
            val rules = edits.filterIsInstance<Change.AccountPolicy>().single().rules
            assertFalse(rules.password)
            assertEquals(true, rules.passwordLogin)
        }
    }

    @Test fun `account updates isolate fields and verify names using the signed in profile`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            fun patch(expected: String) {
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/settings", request.url.encodedPath)
                assertNull(request.url.query)
                assertEquals(expected, request.body!!.utf8())
            }
            server.reply("""{"result":"success"}""")
            server.reply(fixture("profile").replace("Alex Miller", "Alex & Sam"))
            val updated = client.changeName("Alex & Sam")
            assertEquals("alex@example.org", updated.email)
            assertEquals("Alex & Sam", updated.person.name)
            patch("full_name=Alex+%26+Sam")
            assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
            server.reply("""{"result":"success"}""")
            client.requestEmail("alex+demo@example.org")
            patch("email=alex%2Bdemo%40example.org")
            server.enqueue(MockResponse.Builder().code(307).addHeader("Location", "/elsewhere").build())
            assertTrue(runCatching { client.changePassword(" old ", "synthetic+sample") }.exceptionOrNull() is ChatFailure)
            patch("old_password=+old+&new_password=synthetic%2Bsample")
            assertEquals(5, server.requestCount)
        }
    }

    @Test fun `demo rename updates profile, history and memberships without changing delivery address`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = client.myAccount()
        val channels = client.userChannels(before.person.id)
        val updated = client.changeName("River Stone")
        assertEquals("River Stone", updated.person.name)
        assertEquals(before.email, updated.email)
        assertTrue(updated.person in client.people())
        assertEquals(channels, client.userChannels(updated.person.id))
        assertTrue(client.messages(Feed.Recent).messages.any { it.sender == updated.person })
        client.requestEmail("new@example.org")
        assertEquals(before.email, client.myAccount().email)
    }

    @Test fun `a delivery address update alongside a role change still invalidates subscriber permissions`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events").replace("\"delivery_email\":null", "\"delivery_email\":null,\"role\":600"))
            server.reply("""{"result":"success"}""")
            val batch = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.People in batch)
            assertTrue(Change.DeliveryEmails(mapOf(2L to null), otherPeopleChanges = true) in batch)
        }
    }

    @Test fun `email visibility orders audiences by access rather than by their wire values`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(Change.DeliveryEmails(mapOf(2L to null)), batches.last().filterIsInstance<Change.DeliveryEmails>().single())
            val values = batches.map { it.filterIsInstance<Change.Preferences>().single().values[Preference.EmailVisibility] }
            assertEquals(listOf(Setting.EmailAudience.Admins, Setting.EmailAudience.Moderators), values)
            repeat(3) { server.takeRequest() }
            for ((audience, code) in Setting.EmailAudience.entries.zip(listOf(4, 3, 5, 2, 1))) {
                server.reply("""{"result":"success"}""")
                client.setPreference(Preference.EmailVisibility, audience)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/settings", request.url.encodedPath)
                assertEquals("email_address_visibility=$code", request.body!!.utf8())
            }
        }
    }

    @Test fun `home view and escape use the registered server names and recent encoding`() = runBlocking {
        for (level in listOf(218, 453, 454)) MockWebServer().use { server ->
            val client = server.login()
            val home = if (level < 219) "default_view" else "web_home_view"
            val escape = if (level < 219) "escape_navigates_to_default_view" else "web_escape_navigates_to_home_view"
            val recent = if (level < 454) "recent_topics" else "recent"
            fun settings(name: String) = fixture(name).replace("530", level.toString()).replace("web_home_view", home)
                .replace("web_escape_navigates_to_home_view", escape).replace("\"recent\"", "\"$recent\"")
            server.reply(settings("preferences-queue"))
            server.reply(settings("preferences-events"))
            repeat(4) { server.reply("""{"result":"success"}""") }
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Home.Recent, initial[Preference.HomeView])
            assertEquals(Setting.Home.Inbox, updates[Preference.HomeView])
            assertEquals(Setting.Toggle(false), updates[Preference.EscapeHome])
            client.setPreference(Preference.HomeView, Setting.Home.Combined)
            assertEquals("$home=all_messages", server.takeRequest().body!!.utf8())
            client.setPreference(Preference.HomeView, Setting.Home.Recent)
            assertEquals("$home=$recent", server.takeRequest().body!!.utf8())
            client.setPreference(Preference.EscapeHome, Setting.Toggle(true))
            assertEquals("$escape=true", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `channel counters and home summary use independent numeric and boolean settings`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val settings = withTimeout(5_000) { client.changes().take(2).toList() }.map {
                it.filterIsInstance<Change.Preferences>().single().values
            }
            assertEquals(listOf(Setting.ChannelCounts.Unmuted, Setting.ChannelCounts.None), settings.map { it[Preference.ChannelCounts] })
            assertEquals(listOf(Setting.Toggle(true), Setting.Toggle(false)), settings.map { it[Preference.HomeCount] })
            repeat(3) { server.takeRequest() }
            for ((key, value, expected) in listOf(
                Triple(Preference.ChannelCounts, Setting.ChannelCounts.All, "web_stream_unreads_count_display_policy=1"),
                Triple(Preference.HomeCount, Setting.Toggle(false), "web_left_sidebar_unreads_count_summary=false"),
            )) {
                server.reply("""{"result":"success"}""")
                client.setPreference(key, value)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/settings", request.url.encodedPath)
                assertEquals(expected, request.body!!.utf8())
            }
        }
    }

    @Test fun `topic order uses separate account and subscription settings with numeric inheritance`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.TopicOrder.Recent, initial.filterIsInstance<Change.Preferences>().single().values[Preference.TopicOrder])
            assertEquals(Setting.TopicOrder.ResolvedLast, updates.filterIsInstance<Change.Preferences>().single().values[Preference.TopicOrder])
            assertTrue(Change.Channels in updates)
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.TopicOrder, Setting.TopicOrder.Recent)
            val account = server.takeRequest()
            assertEquals("/api/v1/settings", account.url.encodedPath)
            assertEquals("web_left_sidebar_topics_order=1", account.body!!.utf8())
            server.reply(fixture("topic-order"))
            val rows = client.subscriptions()
            server.takeRequest()
            assertEquals(listOf(null, Setting.TopicOrder.Recent, Setting.TopicOrder.ResolvedLast), rows.map { it.options.topicOrder })
            for ((code, target) in rows.withIndex()) {
                val before = rows[(code + 1) % rows.size]
                server.reply("""{"result":"success"}""")
                client.updateOptions(before, before.options.copy(topicOrder = target.options.topicOrder))
                val request = server.takeRequest()
                assertEquals("/api/v1/users/me/subscriptions/properties", request.url.encodedPath)
                assertEquals("""subscription_data=[{"stream_id":${before.channel.id},"property":"web_left_sidebar_topics_order","value":$code}]""",
                    java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
        }
    }

    @Test fun `channel destination settings preserve explicit wire codes and feature level`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single() }
            repeat(3) { server.takeRequest() }
            assertEquals(530, initial.featureLevel)
            assertEquals(Setting.ChannelView.Topics, initial.values[Preference.ChannelView])
            assertEquals(Setting.ChannelView.TopUnread, updates.values[Preference.ChannelView])
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.ChannelView, Setting.ChannelView.Feed)
            assertEquals("web_channel_default_view=2", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `bulk reset uses settings with explicit sorted human targets and a server enforced preservation flag`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val ids = listOf(8L, 6L, 1L, 5L, 2L, 4L, 3L)
            server.registerLevel(client, 443)
            suspend fun denied(key: Preference, targets: List<Long> = ids) {
                val error = runCatching { client.resetPreference(key, Setting.Toggle(true), targets, true) }.exceptionOrNull()
                assertEquals(Problem.Forbidden, (error as ChatFailure).problem)
            }
            denied(Preference.Clock24)
            server.registerLevel(client, 444)
            for (key in listOf(Preference.PrivateExport, Preference.EmailVisibility, Preference.LoginEmails, Preference.Digest,
                    Preference.Marketing, Preference.ProfileZone)) denied(key)
            denied(Preference.Clock24, emptyList()); denied(Preference.Clock24, listOf(1L, 1L))
            val fixture = json.parseToJsonElement(fixture("reset-user-preference")) as kotlinx.serialization.json.JsonObject
            for (preserve in listOf(true, false)) {
                server.reply("""{"result":"success"}""")
                client.resetPreference(Preference.HomeView, Setting.Home.Inbox, ids, preserve)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method); assertEquals("/api/v1/settings", request.url.encodedPath)
                val targets = fixture.getValue("target_users").toString().replace("true", preserve.toString())
                assertEquals("web_home_view=inbox&target_users=$targets", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["target_users"]}""")
            val failure = runCatching { client.resetPreference(Preference.HomeView, Setting.Home.Recent, ids, true) }.exceptionOrNull()
            assertEquals(Problem.Server, (failure as ChatFailure).problem)
            assertTrue(server.takeRequest().body!!.utf8().startsWith("web_home_view=recent_topics&"))
        }
    }

    @Test fun `demo honors personal choices separately from organization preferences`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun home() = demo.changes().first().filterIsInstance<Change.Preferences>().single().values[Preference.HomeView]
        demo.setPreference(Preference.HomeView, Setting.Home.Combined)
        demo.resetPreference(Preference.HomeView, Setting.Home.Inbox, listOf(1L), true)
        assertEquals(Setting.Home.Combined, home())
        demo.resetPreference(Preference.HomeView, Setting.Home.Inbox, listOf(1L), false)
        assertEquals(Setting.Home.Inbox, home())
        assertEquals(Setting.Home.Recent, demo.organizationDefaults().newUsers.home)
    }

    @Test fun `language settings use plain codes and separate personal and organization endpoints and events`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val key = Preference.Language
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("{}")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Language("en"), initial.filterIsInstance<Change.Preferences>().single().values[key])
            assertEquals(Setting.Language("es"), updates.filterIsInstance<Change.Preferences>().single().values[key])
            assertTrue(Change.UserDefaults in updates)
            server.reply(fixture("organization-privacy-queue"))
            server.reply("{}")
            val defaults = client.organizationDefaults()
            assertEquals(Setting.Language("pt-pt"), defaults.language)
            assertEquals(Setting.Language("es"), defaults.resetLanguage)
            repeat(2) { server.takeRequest() }
            server.reply("""{"result":"success"}""")
            client.setPreference(key, Setting.Language("zh-hans"))
            val personal = server.takeRequest()
            assertEquals("/api/v1/settings", personal.url.encodedPath)
            assertEquals("default_language=zh-hans", personal.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.setOrganizationLanguage(Setting.Language("en-gb"))
            val request = server.takeRequest()
            assertEquals("PATCH", request.method)
            assertEquals("/api/v1/realm", request.url.encodedPath)
            assertEquals("default_language=en-gb", request.body!!.utf8())
            assertTrue(runCatching { client.setUserDefault(key, Setting.Language("fr")) }.exceptionOrNull() is ChatFailure)
            server.registerLevel(client, 79)
            assertTrue(runCatching { client.setPreference(key, Setting.Language("fr")) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `web appearance uses typed events plain strings and independent server capabilities`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("{}")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Theme.System, initial[Preference.WebTheme])
            assertEquals(Setting.UserList.Avatar, initial[Preference.UserList])
            assertEquals(Setting.Playback.Hover, initial[Preference.AnimatedPreviews])
            assertEquals(Setting.Theme.Dark, updates[Preference.WebTheme])
            assertEquals(Setting.FontSize(18), updates[Preference.WebFont])
            assertEquals(Setting.Playback.Never, updates[Preference.AnimatedPreviews])
            assertEquals(Setting.Toggle(true), updates[Preference.RightClickActions])
            assertEquals(Setting.Toggle(true), updates[Preference.HideAI])
            server.reply(fixture("organization-privacy-queue"))
            server.reply("{}")
            val defaults = client.organizationDefaults().newUsers
            repeat(2) { server.takeRequest() }
            assertEquals(Setting.Theme.Light, defaults.values[Preference.WebTheme])
            assertFalse(defaults.available(Preference.HideAI))
            assertFalse(defaults.accepts(Preference.WebFont, Setting.FontSize(21)))
            assertFalse(defaults.accepts(Preference.WebSpacing, Setting.LineSpacing(120)))
            assertTrue(defaults.accepts(Preference.WebSpacing, Setting.LineSpacing(131)))
            suspend fun change(key: Preference, value: Setting, expected: String) {
                server.reply("""{"result":"success"}""")
                client.setPreference(key, value)
                assertEquals(expected, server.takeRequest().body!!.utf8())
            }
            change(Preference.WebTheme, Setting.Theme.Light, "color_scheme=3")
            change(Preference.WebFont, Setting.FontSize(12), "web_font_size_px=12")
            change(Preference.WebSpacing, Setting.LineSpacing(158), "web_line_height_percent=158")
            change(Preference.AnimatedPreviews, Setting.Playback.Hover, "web_animate_image_previews=on_hover")
            change(Preference.InactiveChannels, Setting.Policy.Never, "demote_inactive_streams=3")
            change(Preference.UserList, Setting.UserList.Status, "user_list_style=2")
            change(Preference.RightClickActions, Setting.Toggle(true), "web_right_click_opens_message_actions_menu=true")
            server.reply("""{"result":"success"}""")
            client.setUserDefault(Preference.WebTheme, Setting.Theme.Dark)
            val request = server.takeRequest()
            assertEquals("/api/v1/realm/user_settings_defaults", request.url.encodedPath)
            assertEquals("color_scheme=2", request.body!!.utf8())
            server.registerLevel(client, 525)
            val before = server.requestCount
            assertTrue(runCatching { client.setUserDefault(Preference.RightClickActions, Setting.Toggle(true)) }.exceptionOrNull() is ChatFailure)
            assertTrue(runCatching { client.setPreference(Preference.RightClickActions, Setting.Toggle(true)) }.exceptionOrNull() is ChatFailure)
            assertEquals(before, server.requestCount)
        }
    }

    @Test fun `web read on scroll has its own policy independent of Android`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Read.Always, initial[Preference.WebRead])
            assertEquals(Setting.Read.Conversations, updates[Preference.WebRead])
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.WebRead, Setting.Read.Never)
            assertEquals("web_mark_read_on_scroll_policy=3", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `grouping in inbox and channel list sync independently with the web client`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("""{"result":"success"}""")
            val settings = withTimeout(5_000) { client.changes().take(2).toList() }.map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Toggle(false), settings.first()[Preference.InboxFolders])
            assertEquals(Setting.Toggle(true), settings.last()[Preference.InboxFolders])
            assertEquals(Setting.Toggle(false), settings.last()[Preference.ChannelFolders])
            server.reply("""{"result":"success"}""")
            client.setPreference(Preference.ChannelFolders, Setting.Toggle(true))
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/v1/settings", patch.url.encodedPath)
            assertEquals("web_left_sidebar_show_channel_folders=true", patch.body!!.utf8())
            server.reply("""{"result":"success","ignored_parameters_unsupported":["web_inbox_show_channel_folders"]}""")
            assertTrue(runCatching { client.setPreference(Preference.InboxFolders, Setting.Toggle(true)) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `folders register in server order and reconcile all ids with sparse updates and explicit removal`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-folders").replaceFirst("{",
                """{"queue_id":"folders","last_event_id":-1,"zulip_feature_level":418,"max_channel_folder_name_length":40,"""))
            server.reply(fixture("channel-folder-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val registration = server.takeRequest().body!!.utf8()
            assertTrue("channel_folder%22" in registration && "channel_folders%22" in registration)
            server.takeRequest()
            server.takeRequest()
            server.reply(fixture("channel-folders"))
            val folders = client.folders()
            assertEquals("true", server.takeRequest().url.queryParameter("include_archived"))
            assertEquals(listOf(1L, 2L, 3L), folders.map { it.id })
            assertEquals(setOf(Change.Registered, Change.UserPolicy(418), Change.Folders(folders, FolderLimits(40, 1024, true))), batches.first())
            assertEquals(setOf(Change.Folders()), batches.last())
            server.reply(fixture("profile"))
            assertTrue(client.folderAdmin())
            server.takeRequest()
            server.reply(fixture("folder-created"))
            assertEquals(4L, client.createFolder("Mobile", ""))
            val create = server.takeRequest()
            assertEquals("/api/v1/channel_folders/create", create.url.encodedPath)
            assertEquals("name=Mobile&description=", create.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.updateFolder(folders.last(), folders.last().copy(archived = false))
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/v1/channel_folders/3", patch.url.encodedPath)
            assertEquals("is_archived=false", patch.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.orderFolders(listOf(2, 3, 1, 4))
            assertEquals("order=%5B2%2C3%2C1%2C4%5D", server.takeRequest().body!!.utf8())
            server.reply(fixture("subscriptions"))
            val design = client.subscriptions().single { it.channel.id == 20L }
            server.takeRequest()
            assertEquals(1L, design.folder)
            val info = ChannelInfo(design.channel, folder = design.folder)
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.copy(folder = null))
            assertEquals("folder_id=null", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `navigation overrides register and reconcile by exact fragment with sparse patches`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("navigation-views").replaceFirst("{", """{"queue_id":"nav","last_event_id":-1,"""))
            server.reply(fixture("navigation-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val registration = server.takeRequest().body!!.utf8()
            assertTrue("navigation_view%22" in registration && "navigation_views%22" in registration)
            server.takeRequest()
            server.takeRequest()
            server.reply(fixture("navigation-views"))
            val views = client.views()
            assertEquals("/api/v1/navigation_views", server.takeRequest().url.encodedPath)
            assertEquals(setOf(Change.Registered, Change.Views(views)), batches.first())
            assertEquals(setOf(Change.Views()), batches.last())
            val custom = views[1]
            server.reply(fixture("messages"))
            client.messages(Feed.Results(custom.query!!))
            assertEquals("""[{"operator":"channel","operand":20},{"operator":"topic","operand":"Inbox layout"}]""", server.takeRequest().url.queryParameter("narrow"))
            server.reply("""{"result":"success"}""")
            client.saveView(null, NavigationView("feed", false))
            val create = server.takeRequest()
            assertEquals("POST", create.method)
            assertEquals("fragment=feed&is_pinned=false", create.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.saveView(custom, custom.copy(name = "Design"))
            val update = server.takeRequest()
            assertEquals("PATCH", update.method)
            assertEquals("/api/v1/navigation_views/narrow/channel/20-design/topic/Inbox.20layout", update.url.encodedPath)
            assertEquals("name=Design", update.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.removeView(custom.fragment)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals(update.url, delete.url)
            assertEquals(Problem.Server, (runCatching { client.removeView("../settings") }.exceptionOrNull() as ChatFailure).problem)
        }
    }

    @Test fun `requires an HTTPS origin without embedded credentials or paths`() {
        assertEquals("https://office.example.org", account.origin)
        for (invalid in listOf("http://example.org", "https://a@b.org", "example.org/?q=1", "example.org/login")) {
            assertThrows(ChatFailure::class.java) { Account.create(invalid, account.email, account.key) }
        }
    }

    @Test fun `admin profile patch supports restricted fields, user IDs and null even for removal alone`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("user-empty-profile"))
            server.reply(fixture("profile-fields"))
            val profile = client.profile(4)
            repeat(2) { server.takeRequest() }
            assertTrue(profile.fields.all { it.empty })
            val title = profile.fields.single { it.id == 5L }
            assertFalse(title.canEdit)
            val collaborator = profile.fields.single { it.id == 3L }.copy(people = listOf(Person(2, "Maya")))
            server.reply("""{"result":"success"}""")
            client.updateUser(4, UserMutation.ProfileData(listOf(title.copy(value = "Lead"), collaborator)))
            val request = server.takeRequest()
            assertEquals("/api/v1/users/4", request.url.encodedPath)
            assertEquals("PATCH", request.method)
            assertEquals("""profile_data=[{"id":5,"value":"Lead"},{"id":3,"value":[2]}]""", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success"}""")
            client.updateUser(4, UserMutation.ProfileData(listOf(title)))
            val remove = server.takeRequest()
            assertEquals("PATCH", remove.method)
            assertEquals("""profile_data=[{"id":5,"value":null}]""", java.net.URLDecoder.decode(remove.body!!.utf8(), "UTF-8"))
        }
    }

    @Test fun `mention directory keeps active visible addresses and only opted in short text or external fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 455)
            server.reply(fixture("profile-fields").replace("\"type\":1,", "\"type\":1,\"use_for_user_matching\":true,")
                .replace("\"type\":2,", "\"type\":2,\"use_for_user_matching\":true,"))
            server.reply(fixture("mention-members"))
            val matches = client.mentionPeople()
            assertEquals("/api/v1/realm/profile_fields", server.takeRequest().url.encodedPath)
            assertEquals("include_custom_profile_fields=true", server.takeRequest().url.query)
            assertEquals(listOf(2L, 3L, 7L), matches.people.map { it.id })
            assertEquals(mapOf(2L to listOf("maya@example.org", "Designer", "pixelmaya"),
                3L to listOf("user3@demo.example.org"), 7L to listOf("build-bot@demo.example.org")), matches.aliases)
            server.reply(fixture("profile-fields").replace("\"use_for_user_matching\":true", "\"use_for_user_matching\":false"))
            server.reply(fixture("mention-members"))
            assertEquals(listOf("maya@example.org"), client.mentionPeople().aliases[2L])
            server.takeRequest()
            assertNull(server.takeRequest().url.query)
            server.registerLevel(client, 454)
            server.reply(fixture("mention-members"))
            assertEquals(listOf("maya@example.org"), client.mentionPeople().aliases[2L])
            assertEquals("/api/v1/users", server.takeRequest().url.encodedPath)
        }
    }

    @Test fun `public profiles distinguish imported accounts and bot metadata without using API email or private bot data`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("user-bot"))
            val bot = client.profile(7)
            assertEquals("/api/v1/users/7", server.takeRequest().url.encodedPath)
            assertEquals(AccountKind.Bot, bot.accountKind)
            assertEquals(ProfileBot(BotKind.Incoming, ProfileOwner.Assigned(1)), bot.bot)
            assertEquals(bot.bot, DemoClient(load = { fixture(it.removeSuffix(".json")) }).profile(7).bot)
            assertFalse(bot.imported)
            assertTrue(bot.fields.isEmpty())
            server.reply(fixture("user-imported"))
            server.reply(fixture("profile-fields"))
            val imported = client.profileByEmail("user12@demo.example.org")
            assertEquals(12L, imported.person.id)
            assertTrue(imported.imported)
            assertFalse(imported.active)
            assertNull(imported.bot)
            assertNull(imported.email)
            assertEquals("user12@demo.example.org", server.takeRequest().url.pathSegments.last())
            assertEquals("/api/v1/realm/profile_fields", server.takeRequest().url.encodedPath)
            server.reply(fixture("user-imported"))
            assertEquals(Problem.Server, (runCatching { client.profile(7) }.exceptionOrNull() as ChatFailure).problem)
            for (body in listOf(fixture("user-inaccessible"), fixture("user-imported").replace("\"is_imported_stub\":true", "\"is_deleted\":true"))) {
                server.reply(body)
                val failure = runCatching { client.profileByEmail("lookup@demo.example.org") }.exceptionOrNull() as ChatFailure
                assertEquals(Problem.Forbidden, failure.problem)
            }
        }
    }

    @Test fun `only explicit bots have types and null missing invalid and system owners are distinct`() {
        val user = json.decodeFromString<UserCard>(fixture("user-bot")).user
        fun ProfileUser.card() = profile(emptyList(), emptyMap())
        assertNull(user.copy(bot = false).card().bot)
        assertNull(user.copy(bot = null).card().bot)
        assertEquals(ProfileBot(BotKind.Generic, ProfileOwner.None), user.copy(botType = 1, owner = null).card().bot)
        assertEquals(ProfileBot(BotKind.Outgoing, ProfileOwner.System), user.copy(botType = 3, system = true).card().bot)
        assertEquals(ProfileBot(BotKind.Embedded, ProfileOwner.System), user.copy(botType = 4, crossRealm = true).card().bot)
        assertEquals(ProfileBot(BotKind.Unknown, ProfileOwner.Unavailable), user.copy(botType = 99, owner = user.id).card().bot)
        val partial = json.decodeFromString<UserCard>(fixture("user-bot").replace("\"bot_type\":2,\"bot_owner_id\":1,", ""))
        assertEquals(ProfileBot(BotKind.Unknown, ProfileOwner.Unavailable), partial.user.card().bot)
        val placeholder = json.decodeFromString<UserCard>(fixture("user-inaccessible")).user
        assertNull(User(placeholder.id, placeholder.name, botFlag = false, joined = placeholder.joined).entry().accountKind)
    }

    @Test fun `profile fields are ordered and resolve references without exposing a substitute API address`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("user-card"))
            server.reply(fixture("profile-fields"))
            server.reply(fixture("members"))
            val profile = client.profile(2)
            val url = server.takeRequest().url
            assertEquals("/api/v1/users/2", url.encodedPath)
            assertEquals("true", url.queryParameter("include_custom_profile_fields"))
            assertEquals("/api/v1/realm/profile_fields", server.takeRequest().url.encodedPath)
            assertEquals("/api/v1/users", server.takeRequest().url.encodedPath)
            assertEquals(UserRole.Moderator, profile.role)
            assertEquals("/user_avatars/1/maya.png?v=1", profile.avatar)
            assertEquals("maya@example.org", profile.email)
            assertEquals(listOf("she/her", "Design", "Lee Patel, Theo Costa", "Design systems and accessibility.", "", "pixelmaya",
                "https://example.org/portfolio", "maya+ux"), profile.fields.map { it.display })
            assertEquals(listOf(6L, 3L), profile.fields.single { it.kind == FieldKind.People }.people.map { it.id })
            assertEquals("github", profile.fields.single { it.id == 6L }.provider)
            assertEquals(FieldKind.Link, profile.summary.single().kind)
            assertEquals("https://example.org/design/%(username)s", profile.fields.single { it.id == 8L }.pattern)
            server.reply(fixture("user-card").replace("\"maya@example.org\"", "null"))
            server.reply(fixture("profile-fields"))
            server.reply(fixture("members"))
            assertNull(client.profileByEmail("user+2@demo.example.org").email)
            assertEquals("user+2@demo.example.org", server.takeRequest().url.pathSegments.last())
            repeat(2) { server.takeRequest() }
            server.reply(fixture("user-channels"))
            server.reply(fixture("streams"))
            assertEquals(listOf("research"), client.userChannels(2).map { it.name })
            assertEquals("/api/v1/users/2/channels", server.takeRequest().url.encodedPath)
            assertEquals("true", server.takeRequest().url.queryParameter("include_all"))
        }
    }

    @Test fun `registration provides built in profile templates and only unique visible people resolve`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("organization-privacy-queue"))
            server.reply("{}")
            val patterns = client.changes().first().filterIsInstance<Change.ExternalAccounts>().single().patterns
            assertEquals("https://github.com/%(username)s", patterns["github"])
            server.reply(fixture("user-card").replace("[6,3]", "[6,3,6,8,99]"))
            server.reply(fixture("profile-fields"))
            server.reply(fixture("members").replace("\"members\":[", "\"members\":[{\"user_id\":3,\"full_name\":\"Other\"},"))
            val field = client.profile(2).fields.single { it.kind == FieldKind.People }
            assertEquals(listOf(6L, 3L, 8L, 99L), field.people.map { it.id })
            assertEquals(setOf(3L, 8L, 99L), field.unresolvedPeople)
        }
    }

    @Test fun `people fields reject noninteger or partial ID lists`() {
        val fields = json.decodeFromString<ProfileFields>(fixture("profile-fields")).fields
        for (bad in listOf("[6,-1]", "[0]", "[6.0]", "[6e0]", "[\\\"6\\\"]", "[6,null]", "[9223372036854775808]", "6")) {
            val card = json.decodeFromString<UserCard>(fixture("user-card").replace("[6,3]", bad))
            val field = card.user.profile(fields, mapOf(6L to Person(6, "Lee"))).fields.single { it.kind == FieldKind.People }
            assertTrue(field.people.isEmpty())
        }
    }

    @Test fun `profile changes encode references as IDs and clear only the requested fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val about = ProfileField(4, "About", FieldKind.Paragraph, "A & B")
            val team = ProfileField(2, "Team", FieldKind.Choice, "")
            val collaborators = ProfileField(3, "Collaborators", FieldKind.People, "", people = listOf(Person(2, "Maya")))
            server.reply("""{"result":"success"}""")
            client.updateProfile(listOf(about, team, collaborators))
            val patch = server.takeRequest()
            assertEquals("/api/v1/users/me/profile_data", patch.url.encodedPath)
            assertEquals("PATCH", patch.method)
            assertEquals("""data=[{"id":4,"value":"A & B"},{"id":2,"value":null},{"id":3,"value":[2]}]""",
                java.net.URLDecoder.decode(patch.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success"}""")
            client.updateProfile(listOf(team, collaborators.copy(people = emptyList())))
            val clear = server.takeRequest()
            assertEquals("DELETE", clear.method)
            assertEquals("data=[2,3]", java.net.URLDecoder.decode(clear.body!!.utf8(), "UTF-8"))
        }
    }

    @Test fun `preserves the DM participant set when narrowing and replying`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            val page = client.messages(Feed.Recent)
            server.takeRequest()
            val group = page.messages.single { it.id == 105L }.conversation
            assertEquals("dm:4,5", group.key)
            server.reply("""{"messages":[],"found_oldest":true}""")
            client.messages(Feed.Chat(group), Position.Before(105))
            val url = server.takeRequest().url
            assertEquals("105", url.queryParameter("anchor"))
            assertEquals("false", url.queryParameter("include_anchor"))
            assertEquals("""[{"operator":"dm","operand":[4,5]}]""", url.queryParameter("narrow"))
            server.reply("""{"id":114}""")
            assertEquals(114L, client.send(group, "a & b"))
            val post = server.takeRequest()
            assertEquals("POST", post.method)
            assertEquals("type=direct&to=%5B4%2C5%5D&content=a+%26+b&read_by_sender=true", post.body!!.utf8())
        }
    }

    @Test fun `general chat respects current and legacy organization policies without using display names on the wire`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun rules(queue: String, events: String): List<TopicRules> {
                server.reply(queue)
                server.reply(events)
                server.reply("""{"result":"success"}""")
                val batches = withTimeout(5_000) { client.changes().take(2).toList() }
                assertTrue(server.takeRequest().body!!.utf8().contains("empty_topic_name"))
                repeat(2) { server.takeRequest() }
                return batches.map { it.filterIsInstance<Change.Topics>().single().rules }
            }
            val modern = TopicRules("general chat", true, 80, true)
            assertEquals(listOf(modern, modern.copy(allowEmpty = false)), rules(fixture("topic-rules-queue"), fixture("topic-rules-events")))
            val legacy = TopicRules("(no topic)", false, 60, false)
            assertEquals(listOf(legacy, legacy.copy(allowEmpty = true)), rules(
                """{"queue_id":"old","last_event_id":-1,"zulip_feature_level":334,"realm_empty_topic_display_name":"(no topic)","realm_mandatory_topics":true}""",
                """{"events":[{"id":1,"type":"realm","op":"update_dict","data":{"mandatory_topics":false}}]}"""))
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val empty = Conversation.Thread(Channel(20, "design"), "")
        val sent = demo.send(empty, "Hi")
        val results = demo.messages(Feed.Results(Search("topic:\"\"")), Position.Latest, 75).messages
        assertTrue(results.all { (it.conversation as? Conversation.Thread)?.topic == "" })
        assertEquals(sent, results.last().id)
    }

    @Test fun `preserves empty topics and channel IDs`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("subscriptions"))
            val support = client.channels().single { it.id == 60L }
            server.takeRequest()
            server.reply("""{"topics":[{"name":"","max_id":102}]}""")
            val thread = Conversation.Thread(support, client.topics(support).single().name)
            assertEquals("/api/v1/users/me/60/topics", server.takeRequest().url.encodedPath)
            server.reply("""{"id":115}""")
            client.send(thread, "hi")
            assertEquals("type=channel&to=60&topic=&content=hi&read_by_sender=true", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `invitation options resolve recursive permissions, omit inaccessible channels and release queues`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for (owner in listOf(false, true)) {
                server.reply(if (owner) fixture("profile") else fixture("profile").replace("100", "400"))
                server.reply(fixture("invite-options"))
                server.reply("""{"result":"success"}""")
                val options = client.inviteOptions()
                assertEquals("/api/v1/users/me", server.takeRequest().url.encodedPath)
                val request = server.takeRequest()
                assertEquals("/api/v1/register", request.url.encodedPath)
                assertTrue(request.body!!.utf8().contains("default_streams"))
                val cleanup = server.takeRequest()
                assertEquals("DELETE", cleanup.method)
                assertEquals("queue_id=invite-options", cleanup.body!!.utf8())
                assertEquals(listOf(10L), options.defaults.map { it.id })
                assertEquals(if (owner) listOf(20L, 10L, 40L) else listOf(10L, 40L), options.channels.map { it.channel.id })
                assertEquals(listOf(11L), options.groups.map { it.id })
                assertEquals(owner, options.welcome)
                assertTrue(UserRole.Member in options.roles)
                assertTrue(InviteMethod.Email in options.methods)
                assertEquals(owner, UserRole.Owner in options.roles)
            }
            server.reply(fixture("profile"))
            server.reply(fixture("invite-options").replace("realm_user_groups", "missing"))
            server.reply("""{"result":"success"}""")
            assertTrue(runCatching { client.inviteOptions() }.exceptionOrNull() is ChatFailure)
            repeat(2) { server.takeRequest() }
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `batch invitations report partial success and never promote unreviewed server addresses`() = runBlocking {
        val input = NewInvite(method = InviteMethod.Email, notify = false,
            addresses = "Maya@example.org,robin@example.org\n jo+test@example.org, maya@example.org")
        MockWebServer().use { server ->
            val client = server.login()
            fun reject(body: String) = server.enqueue(MockResponse.Builder().code(400).body(body).build())
            reject(fixture("invite-partial"))
            val result = client.sendInvitations(input, true)
            assertEquals(InviteDelivery(true, listOf("Maya@example.org", "robin@example.org"), setOf("robin@example.org")), result)
            assertFalse(result.toString().contains("@"))
            val request = server.takeRequest()
            assertEquals("/api/v1/invites", request.url.encodedPath)
            assertNull(request.url.query)
            assertEquals("POST", request.method)
            val fields = request.body!!.utf8().split('&').associate { field ->
                field.substringBefore('=') to java.net.URLDecoder.decode(field.substringAfter('='), "UTF-8")
            }
            assertEquals("Maya@example.org,robin@example.org,jo+test@example.org", fields["invitee_emails"])
            assertEquals("false", fields["notify_referrer_on_join"])
            assertEquals("[]", fields["stream_ids"])
            reject(fixture("invite-partial").replace("maya@example.org", "other@example.org"))
            assertTrue(runCatching { client.sendInvitations(input, true) }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            reject("""{"result":"error","code":"INVITATION_FAILED","sent_invitations":false,"errors":[],"license_limit_reached":true}""")
            assertEquals(InviteLimit.Licenses, client.sendInvitations(input, true).limit)
            server.takeRequest()
            server.reply("""{"result":"success","msg":""}""")
            assertEquals(InviteDelivery(true), client.sendInvitations(input.copy(notify = true), false))
            assertFalse(server.takeRequest().body!!.utf8().contains("notify_referrer_on_join"))
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertEquals(2, demo.sendInvitations(input, true).rejected.size)
        val created = demo.invitations().items.single { it.email == "jo+test@example.org" }
        assertFalse(created.notify)
        assertFalse(created.key.reusable)
        assertEquals(604800L, created.expires!! - created.created)
    }

    @Test fun `link creation distinguishes server duration and welcome defaults from explicit clearing`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun create(input: NewInvite): Map<String, String> {
                server.reply(fixture("invite-link"))
                assertTrue(client.createInviteLink(input).startsWith("https://office.example.org/join/"))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals("/api/v1/invites/multiuse", request.url.encodedPath)
                assertNull(request.url.query)
                return request.body!!.utf8().split('&').associate { field ->
                    field.substringBefore('=') to java.net.URLDecoder.decode(field.substringAfter('='), "UTF-8")
                }
            }
            val defaults = mapOf("invite_as" to "400", "include_realm_default_subscriptions" to "true", "stream_ids" to "[]")
            assertEquals(defaults, create(NewInvite(period = InvitePeriod.Default)))
            assertEquals(defaults + mapOf("invite_expires_in_minutes" to "null", "welcome_message_custom_text" to ""),
                create(NewInvite(period = InvitePeriod.Never, welcome = InviteWelcome.None)))
            val guest = NewInvite(UserRole.Guest, InvitePeriod.Custom, "90", false,
                setOf(InviteChannel(Channel(40, "releases", true), false)), setOf(InviteGroup(11, "Design")), InviteWelcome.Custom, "Hey & hello!")
            assertEquals(mapOf("invite_as" to "600", "include_realm_default_subscriptions" to "false", "stream_ids" to "[40]",
                "invite_expires_in_minutes" to "90", "welcome_message_custom_text" to "Hey & hello!", "group_ids" to "[11]"), create(guest))
        }
    }

    @Test fun `pending invitations separate overlapping ids and subscribe to invitation invalidations`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("invitation-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.Invitations in changes)
            assertTrue(server.takeRequest().body!!.utf8().contains("invites_changed"))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("invites"))
            val pending = client.invitations()
            val (mail, link, legacy) = pending.items
            assertEquals("/api/v1/invites", server.takeRequest().url.encodedPath)
            assertEquals(mail.key.id, link.key.id)
            assertNull(mail.expires)
            assertEquals(UserRole.Moderator, legacy.role)
            assertTrue(legacy.notify)
            assertFalse(link.notify)
            assertNull(pending.link(mail.key))
            val invitation = requireNotNull(AccountPage.invitation(pending.link(link.key)!!))
            assertEquals("https://demo.example.org", invitation.origin)
            assertEquals(pending.link(link.key), invitation.launchUrl())
            assertFalse(pending.toString().contains("syntheticinvite"))
            repeat(3) { server.reply("""{"result":"success"}""") }
            client.resendInvitation(mail.key.id)
            client.revokeInvitation(link.key)
            client.revokeInvitation(mail.key)
            for ((method, path) in listOf("POST" to "1/resend", "DELETE" to "multiuse/1", "DELETE" to "1")) {
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/invites/$path", request.url.encodedPath)
                assertEquals(0L, request.bodySize)
            }
        }
        var now = 1_800_000_000L
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) }, now = { now })
        val (mail, link, email) = demo.invitations().items
        assertNull(mail.expires)
        assertEquals(now + 3600, email.expires)
        assertEquals(now + 3 * 86_400, link.expires)
        now += 60
        assertEquals(link, demo.invitations().items.single { it.key == link.key })
        demo.revokeInvitation(link.key)
        assertNull(demo.invitations().link(link.key))
        demo.resendInvitation(mail.key.id)
        assertTrue(mail in demo.invitations().items)
    }

    @Test fun `default channel discovery requires explicit flags and changes use numeric ids without touching membership`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply("""{"queue_id":"defaults","last_event_id":-1}""")
            server.reply(fixture("default-channel-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            assertTrue("default_streams%22" in server.takeRequest().body!!.utf8())
            server.takeRequest()
            server.takeRequest()
            assertEquals(setOf(Change.DefaultChannels), batches.last())
            server.reply(fixture("default-channels"))
            assertEquals(listOf(DefaultChannel(Channel(10, "general"), false, true),
                DefaultChannel(Channel(80, "changelog"), true, false)), client.defaultChannels())
            val get = server.takeRequest()
            assertEquals("/api/v1/streams", get.url.encodedPath)
            assertEquals("true", get.url.queryParameter("include_default"))
            assertEquals("true", get.url.queryParameter("include_web_public"))
            server.reply(fixture("streams"))
            assertTrue(runCatching { client.defaultChannels() }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            for (method in listOf("POST", "DELETE")) {
                server.reply("""{"result":"success"}""")
                client.setDefaultChannel(80, method == "POST")
                val change = server.takeRequest()
                assertEquals(method, change.method)
                assertEquals("/api/v1/default_streams", change.url.encodedPath)
                assertEquals("stream_id=80", change.body!!.utf8())
            }
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val subscriptions = demo.subscriptions()
        demo.setDefaultChannel(80, true)
        demo.setDefaultChannel(10, false)
        assertEquals(80L, demo.defaultChannels().single { it.selected }.channel.id)
        assertEquals(subscriptions, demo.subscriptions())
        assertTrue(runCatching { demo.setDefaultChannel(40, true) }.exceptionOrNull() is ChatFailure)
        demo.archive(80, true)
        demo.archive(80, false)
        assertFalse(demo.defaultChannels().any { it.selected })
    }

    @Test fun `profile channels join visible metadata, membership, subscription authority and exact user status`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("profile-channels-queue"))
            server.reply(fixture("profile-channels-events"))
            server.reply("""{"result":"success"}""")
            val policies = withTimeout(5_000) { client.changes().take(2).toList() }.map { it.filterIsInstance<Change.UserPolicy>().single() }
            assertEquals(GroupPermission(emptySet(), setOf(12L)), policies.first().addSubscribers)
            assertEquals(25, policies.first().subscriptionMessageLimit)
            assertEquals(GroupPermission(setOf(2L), setOf(11L)), policies.last().addSubscribers)
            repeat(3) { server.takeRequest() }
            server.reply(fixture("user-channels"))
            server.reply(fixture("profile-channels"))
            val rows = client.channelMemberships(2)
            assertEquals(listOf(true, false), rows.map { it.subscribed })
            assertEquals(setOf(12L), rows.first().info.permissions.remove?.groups)
            assertEquals(setOf(10L), rows.first().info.permissions.administer?.groups)
            assertEquals(GroupPermission(setOf(1L), setOf(12L)), rows.last().info.permissions.add)
            assertEquals(setOf(11L), rows.last().info.permissions.subscribe?.groups)
            repeat(2) { server.takeRequest() }
            server.reply(fixture("subscription-status"))
            assertFalse(client.isSubscribed(2, 80))
            assertEquals("/api/v1/users/2/subscriptions/80", server.takeRequest().url.encodedPath)
            server.reply(fixture("members"))
            assertEquals(UserRole.Owner, client.subscriptionUsers(2).first().role)
            assertEquals("[1,2]", server.takeRequest().url.queryParameter("user_ids"))
        }
    }

    @Test fun `notification choices are sent in the membership form for the selected principal only`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val channel = Channel(70, "research")
            val person = Person(2, "Maya")
            for (adding in listOf(true, false)) {
                server.reply(fixture("stream-info"))
                server.reply(if (adding) """{"result":"success","subscribed":{"2":["research"]}}""" else fixture("subscriber-removed"))
                client.subscribe(channel, adding, person, notify = !adding)
                server.takeRequest()
                val request = server.takeRequest()
                assertEquals(if (adding) "POST" else "DELETE", request.method)
                assertEquals(if (adding) """subscriptions=[{"name":"research"}]&principals=[2]&send_new_subscription_messages=false"""
                    else """subscriptions=["research"]&principals=[2]&send_messages_to_removed_subscribers=true""",
                    java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
        }
    }

    @Test fun `bulk subscriptions send one exact set of principals and honor both notification limit names`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val channel = Channel(70, "research")
            val registration = fixture("profile-channels-queue")
            for (level in listOf(396, 397, 514, 515)) {
                val data = registration.replace("515", level.toString())
                server.reply(if (level >= 515) data else data.replace("max_bulk_subscription", "max_bulk_new_subscription"))
                server.reply("{}")
                val policy = client.changes().first().filterIsInstance<Change.UserPolicy>().single()
                repeat(2) { server.takeRequest() }
                assertEquals(if (level < 397) null else 25, policy.subscriptionMessageLimit)
                if (level < 397) assertTrue(runCatching { client.subscribeMany(channel, setOf(2, 6), true) }.exceptionOrNull() is ChatFailure)
                val notify = (level != 515).takeIf { level >= 397 }
                server.reply(if (notify == true) fixture("bulk-subscriptions") else """{"result":"success"}""")
                assertEquals(notify?.takeIf { it }, client.subscribeMany(channel, setOf(6, 2), notify))
                val request = server.takeRequest()
                assertEquals("POST", request.method); assertEquals("/api/v1/users/me/subscriptions", request.url.encodedPath)
                val tail = notify?.let { "&send_new_subscription_messages=$it" }.orEmpty()
                assertEquals("""subscriptions=[{"name":"research"}]&principals=[2,6]$tail""", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            val before = server.requestCount
            for (ids in listOf(emptySet(), setOf(1L, 3L), setOf(-1L))) {
                assertTrue(runCatching { client.subscribeMany(channel, ids, false) }.exceptionOrNull() is IllegalArgumentException)
            }
            assertEquals(before, server.requestCount)
        }
    }

    @Test fun `bulk removal sends one DELETE with exact principals and a supported notification choice`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val channel = Channel(70, "research")
            for (level in listOf(514, 515)) {
                server.reply(fixture("profile-channels-queue").replace("515", level.toString()))
                server.reply("{}")
                client.changes().first()
                repeat(2) { server.takeRequest() }
                val notify = true.takeIf { level >= 515 }
                val before = server.requestCount
                for (ids in listOf(emptySet(), setOf(1L, 2L), setOf(0L))) {
                    assertTrue(runCatching { client.unsubscribeMany(channel, ids, notify) }.exceptionOrNull() is IllegalArgumentException)
                }
                assertTrue(runCatching { client.unsubscribeMany(channel, setOf(2L), true.takeIf { level < 515 }) }
                    .exceptionOrNull() is ChatFailure)
                assertEquals(before, server.requestCount)
                server.reply(if (notify == true) fixture("bulk-unsubscribed") else """{"result":"success","removed":["research","research"],"not_removed":[]}""")
                assertEquals(notify, client.unsubscribeMany(channel, setOf(6, 2), notify))
                val request = server.takeRequest()
                assertEquals("DELETE", request.method)
                assertEquals("/api/v1/users/me/subscriptions", request.url.encodedPath)
                val tail = if (notify == true) "&send_messages_to_removed_subscribers=true" else ""
                assertEquals("""subscriptions=["research"]&principals=[2,6]$tail""", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            server.reply("""{"result":"success","removed":[],"not_removed":["research"]}""")
            assertNull(client.unsubscribeMany(channel, setOf(2, 6), false))
            assertTrue(java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8").endsWith("&send_messages_to_removed_subscribers=false"))
        }
    }

    @Test fun `demo bulk removal checks the whole selection before changing subscriptions`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val channel = demo.channelInfo(40).channel
        val before = demo.subscriberIds(channel.id)
        for (ids in listOf(emptySet(), setOf(1L, 2L), setOf(2L, 6L))) {
            assertTrue(runCatching { demo.unsubscribeMany(channel, ids, true) }.exceptionOrNull() is ChatFailure)
            assertEquals(before, demo.subscriberIds(channel.id))
        }
        assertEquals(false, demo.unsubscribeMany(channel, setOf(2, 3), true))
        assertEquals(setOf(1L), demo.subscriberIds(channel.id))
    }

    @Test fun `bulk subscriptions in the demo validate the whole set before adding people or bots`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val channel = demo.channelInfo(40).channel
        val before = demo.subscriberIds(channel.id)
        assertTrue(runCatching { demo.subscribeMany(channel, setOf(6, 99), true) }.exceptionOrNull() is ChatFailure)
        assertEquals(before, demo.subscriberIds(channel.id))
        assertEquals(false, demo.subscribeMany(channel, setOf(6, 7), true))
        assertEquals(before + setOf(6L, 7L), demo.subscriberIds(channel.id))
    }

    @Test fun `discovery reads optional metrics from the ordinary visible channel list`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("streams"))
            val rows = client.discover()
            val request = server.takeRequest()
            assertEquals("/api/v1/streams", request.url.encodedPath)
            assertEquals("include_web_public=true", request.url.encodedQuery)
            assertEquals(listOf(70L, 80L), rows.map { it.channel.id })
            assertEquals(listOf(1L, null), rows.map { it.folder })
            assertEquals(listOf(24, null), rows.map { it.weeklyTraffic })
            assertEquals(listOf(5, null), rows.map { it.subscriberCount })

            server.reply("""{"result":"success","streams":[
                {"stream_id":1,"name":"zero","stream_weekly_traffic":0,"subscriber_count":0},
                {"stream_id":2,"name":"missing"},
                {"stream_id":3,"name":"invalid","stream_weekly_traffic":-1,"subscriber_count":-1}
            ]}""")
            val sparse = client.discover()
            assertEquals(listOf(0, null, null), sparse.map { it.weeklyTraffic })
            assertEquals(listOf(0, null, null), sparse.map { it.subscriberCount })
        }
    }

    @Test fun `channel membership validates the name and distinguishes self from other subscribers`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("streams"))
            val catalog = client.discover()
            assertEquals(listOf(70L, 80L), catalog.map { it.channel.id })
            assertTrue(catalog.last().webPublic)
            assertEquals("/api/v1/streams", server.takeRequest().url.encodedPath)
            val research = catalog.first().channel
            server.reply(fixture("subscribers"))
            server.reply(fixture("members"))
            val members = client.subscribers(research.id)
            assertEquals(listOf("Maya Chen", "Lee Patel"), members.map { it.name })
            assertEquals("/api/v1/streams/70/members", server.takeRequest().url.encodedPath)
            server.takeRequest()
            server.reply(fixture("stream-info"))
            server.reply("""{"result":"success","subscribed":{"1":["research"]},"already_subscribed":{}}""")
            client.subscribe(research, true)
            assertEquals("/api/v1/streams/70", server.takeRequest().url.encodedPath)
            val join = server.takeRequest()
            assertEquals("/api/v1/users/me/subscriptions", join.url.encodedPath)
            assertEquals("POST", join.method)
            assertEquals("""subscriptions=[{"name":"research"}]""", java.net.URLDecoder.decode(join.body!!.utf8(), "UTF-8"))
            server.reply(fixture("stream-info"))
            server.reply("""{"result":"success","removed":["research"],"not_removed":[]}""")
            client.subscribe(research, false, members.first())
            server.takeRequest()
            val leave = server.takeRequest()
            assertEquals("DELETE", leave.method)
            assertEquals("""subscriptions=["research"]&principals=[2]""", java.net.URLDecoder.decode(leave.body!!.utf8(), "UTF-8"))
            server.reply(fixture("stream-info"))
            val before = server.requestCount
            assertTrue(runCatching { client.subscribe(research.copy(name = "old name"), true) }.exceptionOrNull() is ChatFailure)
            assertEquals(before + 1, server.requestCount)
        }
    }

    @Test fun `subscriptions distinguish inactive from unknown activity and demo posts reactivate channels`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("subscriptions"))
            val rows = client.subscriptions().associateBy { it.channel.id }
            assertNull(rows.getValue(10).recentlyActive)
            assertEquals(true, rows.getValue(30).recentlyActive)
            assertEquals(false, rows.getValue(40).recentlyActive)
            assertTrue(rows.getValue(40).channel.private)
            assertEquals(false, rows.getValue(60).recentlyActive)
            assertEquals("/api/v1/users/me/subscriptions", server.takeRequest().url.encodedPath)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun support() = demo.subscriptions().single { it.channel.id == 60L }
        assertEquals(false, support().recentlyActive)
        demo.send(Conversation.Thread(support().channel, "Help"), "reply")
        assertEquals(true, support().recentlyActive)
    }

    @Test fun `channel preferences preserve inherited alerts and only submit changed properties`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("subscriptions"))
            val design = client.subscriptions().single { it.channel.id == 20L }
            server.takeRequest()
            val options = design.options
            assertEquals(mapOf(ChannelAlert.Desktop to false, ChannelAlert.Email to true), options.alerts)
            assertEquals("#6996cf", options.color)
            server.reply("""{"result":"success"}""")
            client.updateOptions(design, options.copy(muted = true, color = "#11aaff", alerts = options.alerts + (ChannelAlert.Push to false)))
            val update = server.takeRequest()
            assertEquals("POST", update.method)
            assertEquals("/api/v1/users/me/subscriptions/properties", update.url.encodedPath)
            assertEquals("""subscription_data=[{"stream_id":20,"property":"is_muted","value":true},{"stream_id":20,"property":"color","value":"#11aaff"},{"stream_id":20,"property":"push_notifications","value":false}]""",
                java.net.URLDecoder.decode(update.body!!.utf8(), "UTF-8"))
            server.reply(fixture("subscribed-queue"))
            server.reply("""{"result":"success"}""")
            val initial = withTimeout(5_000) { client.changes().take(1).toList().single() }
            val subscription = initial.filterIsInstance<Change.Subscriptions>().single().items.single()
            assertTrue(subscription.options.pinned && subscription.options.muted)
            assertEquals(false, subscription.recentlyActive)
            assertEquals(design.channel, subscription.channel)
            assertTrue(""""notification_settings_null":true""" in java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8"))
            server.takeRequest() // queue cleanup
            val defaults = mapOf(ChannelAlert.Push to false, ChannelAlert.Sound to true, ChannelAlert.Email to false,
                ChannelAlert.Desktop to false, ChannelAlert.Wildcard to true)
            val reset = subscription.options.resetNotifications(subscription.options, defaults)
            server.reply("""{"result":"success"}""")
            client.updateOptions(subscription, reset)
            assertEquals("""subscription_data=[{"stream_id":20,"property":"is_muted","value":false},{"stream_id":20,"property":"email_notifications","value":false},{"stream_id":20,"property":"wildcard_mentions_notify","value":true}]""",
                java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success","ignored_parameters_unsupported":["subscription_data"]}""")
            assertTrue(runCatching { client.updateOptions(subscription, reset) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `demo muted search respects followed and explicitly unmuted topics`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val design = client.subscriptions().single { it.channel.id == 20L }
        client.updateOptions(design, design.options.copy(muted = true))
        val muted = Feed.Results(Search("is:muted"))
        val thread = Conversation.Thread(design.channel, "Inbox layout")
        assertTrue(client.messages(muted).messages.any { it.conversation.key == thread.key })
        for (policy in listOf(TopicVisibility.Followed, TopicVisibility.Unmuted)) {
            client.visibility(thread, policy)
            assertEquals(listOf("Type scale", "Motion", "Motion", "Type scale"), client.messages(muted).messages.map { it.conversation.title })
        }
    }

    @Test fun `private creation subscribes self and never announces a private name`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-created"))
            val created = client.createChannel(NewChannel("Review", "A & B", ChannelAccess.Private, announce = true))
            assertEquals(Channel(91, "Review", true), created)
            val request = server.takeRequest()
            assertEquals("/api/v1/channels/create", request.url.encodedPath)
            assertEquals("name=Review&description=A+%26+B&subscribers=%5B1%5D&invite_only=true&history_public_to_subscribers=false",
                request.body!!.utf8())
        }
    }

    @Test fun `demo private membership is separate from other channels and leaving hides discovery`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val private = client.createChannel(NewChannel("Notes", access = ChannelAccess.Private))
        val maya = client.people().single { it.id == 2L }
        assertEquals(listOf(client.me), client.subscribers(private.id))
        client.subscribe(private, true, maya)
        assertTrue(maya in client.subscribers(private.id))
        client.subscribe(private, false, maya)
        assertTrue(maya in client.subscribers(20))
        client.subscribe(private, false)
        assertFalse(private in client.channels())
        assertFalse(client.discover().any { it.channel == private })
    }

    @Test fun `channel creation watches audience permissions and applies defaults and topic policy in the initial request`() = runBlocking {
        val input = NewChannel("News", access = ChannelAccess.Web, defaultChannel = true, topics = TopicPolicy.GeneralOnly, folder = 1)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-creation-queue"))
            server.reply(fixture("channel-creation-events"))
            server.reply("""{"result":"success"}""")
            val (initial, changed) = withTimeout(5_000) { client.changes().take(2).toList() }.map {
                it.filterIsInstance<Change.ChannelCreation>().single().policy
            }
            assertTrue(initial.spectators && initial.webEnabled)
            assertEquals(GroupPermission(setOf(1), setOf(11)), initial.privateGroup)
            assertEquals(initial.copy(spectators = false, privateGroup = initial.web, topics = GroupPermission(setOf(2), emptySet())), changed)
            repeat(3) { server.takeRequest() }
            server.reply(fixture("channel-created"))
            assertEquals(Channel(91, "News"), client.createChannel(input))
            val request = server.takeRequest()
            assertEquals("/api/v1/channels/create", request.url.encodedPath)
            assertEquals("name=News&description=&folder_id=1&subscribers=%5B1%5D&invite_only=false&announce=false&is_web_public=true&is_default_stream=true&topics_policy=empty_topic_only",
                request.body!!.utf8())
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val created = demo.createChannel(input)
        assertTrue(demo.defaultChannels().single { it.channel == created }.let { it.selected && it.webPublic })
        assertEquals(TopicPolicy.GeneralOnly, demo.channelInfo(created.id).topics)
    }

    @Test fun `channel creation uses initial grants without patch envelopes and rejects unavailable rules`() = runBlocking {
        val input = NewChannel("Team", permissions = mapOf(ChannelRule.Post to GroupPermission(emptySet(), setOf(11)),
            ChannelRule.CreateTopic to GroupPermission(setOf(1), setOf(12))))
        MockWebServer().use { server ->
            val client = server.login()
            suspend fun register(level: Int) {
                server.reply("""{"queue_id":"g","last_event_id":-1,"zulip_feature_level":$level}""")
                server.reply("""{"result":"success"}""")
                client.changes().first()
                repeat(2) { server.takeRequest() }
            }
            register(440)
            assertTrue(runCatching { client.createChannel(input) }.exceptionOrNull() is ChatFailure)
            register(441)
            assertTrue(runCatching { client.createChannel(input.withAccess(ChannelAccess.Private)) }.exceptionOrNull() is ChatFailure)
            server.reply(fixture("channel-created"))
            client.createChannel(input)
            val request = server.takeRequest()
            assertEquals("/api/v1/channels/create", request.url.encodedPath)
            val body = java.net.URLDecoder.decode(request.body!!.utf8(), Charsets.UTF_8)
            assertEquals("""name=Team&description=&subscribers=[1]&invite_only=false&announce=false&can_send_message_group=11&can_create_topic_group={"direct_members":[1],"direct_subgroups":[12]}""", body)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val channel = demo.createChannel(input)
        val actual = demo.channelInfo(channel.id)
        input.permissions.forEach { (rule, value) -> assertEquals(value, actual.permission(rule)) }
        assertEquals(actual.posting, demo.subscriptions().single { it.channel == channel }.posting)
    }

    @Test fun `channel creation sends exactly the selected people and bots in one request`() = runBlocking {
        val maya = ChannelSubscriber(Person(2, "Maya Chen"), UserRole.Moderator)
        val bot = ChannelSubscriber(Person(7, "Build reports"), UserRole.Bot)
        val selection = InitialSubscribers(false, listOf(maya, bot))
        val input = NewChannel("Reports", subscribers = selection)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-created"))
            client.createChannel(input)
            assertEquals("name=Reports&description=&subscribers=%5B2%2C7%5D&invite_only=false&announce=false", server.takeRequest().body!!.utf8())
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val created = demo.createChannel(input)
        assertEquals(listOf(maya.person, bot.person), demo.subscribers(created.id))
        assertFalse(demo.channels().contains(created))
        assertTrue(created in demo.userChannels(bot.person.id))
        val joined = demo.createChannel(input.copy(name = "Together", subscribers = selection.copy(includeMe = true)))
        assertTrue(joined in demo.channels())
        assertEquals(setOf(1L, 2L, 7L), demo.subscribers(joined.id).map { it.id }.toSet())
    }

    @Test fun `demo preview and send use current linkifiers without rewriting source or inline code`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val text = "#123 `#123` [#123](https://other.example.org)"
        val html = "<p><a href=\"https://issues.example.org/123\">#123</a> <code>#123</code> <a href=\"https://other.example.org\">#123</a></p>"
        assertEquals(html, demo.render(text))
        val chat = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        val id = demo.send(chat, text)
        assertEquals(text, demo.source(id))
        assertEquals(html, demo.messages(Feed.Chat(chat), Position.Latest, 10).messages.single { it.id == id }.html)
        demo.changeLinkifiers(LinkifierChange.Remove(8), 525)
        assertEquals("<p>#123</p>", demo.render("#123"))
    }

    @Test fun `organization image settings require recognized sources and valid limits and honor the plan`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): Map<OrganizationImage, ImageSetting> {
                server.reply(snapshot); server.reply("{}")
                val value = client.organizationDefaults().images
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            val all = load(queue)
            assertEquals(OrganizationImage.entries.toSet(), all.keys)
            assertEquals(ImageSetting(2), all[OrganizationImage.Icon])
            assertEquals(ImageSetting(4), all[OrganizationImage.DarkLogo])
            assertEquals(all, load(queue.replace("525", "71").replace("file_size_mib", "file_size")))
            assertEquals(setOf(OrganizationImage.Icon), load(queue.replace("\"realm_plan_type\":3", "\"realm_plan_type\":2")).keys)
            assertEquals(setOf(OrganizationImage.Icon), load(queue.replace("\"zulip_plan_is_not_limited\":true", "\"zulip_plan_is_not_limited\":false")).keys)
            assertTrue(load(queue.replace("\"realm_icon_source\":\"G\"", "\"realm_icon_source\":\"?\"")
                .replace("\"max_logo_file_size_mib\":4", "\"max_logo_file_size_mib\":0")).isEmpty())
            val uploaded = queue.replace("\"realm_night_logo_source\":\"D\"", "\"realm_night_logo_source\":\"U\"")
            assertEquals("/static/default.svg?version=0", load(uploaded)[OrganizationImage.DarkLogo]?.uploadedUrl)
            assertFalse(OrganizationImage.DarkLogo in load(uploaded.replace("realm_night_logo_url", "missing")))
            server.reply(queue); server.reply(fixture("organization-image-events")); server.reply("{}")
            assertTrue(Change.OrganizationProfileChanged in withTimeout(5_000) { client.changes().take(2).toList().last() })
        }
    }

    @Test fun `organization images use one multipart upload and independent resets for each theme`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val bytes = byteArrayOf(23, 8, 63)
        MockWebServer().use { server ->
            val client = server.login()
            for (kind in OrganizationImage.entries) {
                val icon = kind == OrganizationImage.Icon
                val path = if (icon) "/api/v1/realm/icon" else "/api/v1/realm/logo"
                val night = (kind == OrganizationImage.DarkLogo).toString()
                server.reply("""{"result":"success"}""")
                client.setOrganizationImage(kind, bytes)
                val upload = server.takeRequest()
                assertEquals("POST", upload.method)
                assertEquals(path, upload.url.encodedPath)
                val body = upload.body!!.utf8()
                assertEquals(1, body.split("filename=").size - 1)
                assertTrue("Content-Type: image/png" in body && bytes.decodeToString() in body)
                if (icon) assertFalse("night" in body) else assertTrue("name=\"night\"\r\n\r\n$night\r\n" in body)
                server.reply("""{"result":"success"}""")
                client.setOrganizationImage(kind, null)
                val reset = server.takeRequest()
                assertEquals("DELETE", reset.method)
                assertEquals(path, reset.url.encodedPath)
                assertEquals(if (icon) null else "night=$night", reset.url.query)
                demo.setOrganizationImage(kind, bytes)
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["night"]}""")
            assertTrue(runCatching { client.setOrganizationImage(OrganizationImage.DarkLogo, bytes) }.exceptionOrNull() is ChatFailure)
        }
        val before = demo.organizationDefaults().images
        val output = java.io.ByteArrayOutputStream()
        demo.downloadAvatar(before.getValue(OrganizationImage.LightLogo).uploadedUrl!!, output)
        assertArrayEquals(bytes, output.toByteArray())
        demo.setOrganizationImage(OrganizationImage.DarkLogo, null)
        assertEquals(before + (OrganizationImage.DarkLogo to ImageSetting(4)), demo.organizationDefaults().images)
    }

    @Test fun `organization profile preserves exact Markdown, clears descriptions and updates only changed fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): OrganizationProfile? {
                server.reply(snapshot); server.reply("{}")
                val value = client.organizationDefaults().profile
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            assertNull(load(queue.replace("realm_description", "other_field")))
            assertNull(load(queue.replace("\"Northstar\"", "false")))
            val current = requireNotNull(load(queue))
            assertEquals(OrganizationProfile("Northstar", "Welcome to **Northstar**.", OrganizationType.Business, false), current)
            suspend fun patch(next: OrganizationProfile, body: String) {
                server.reply("""{"result":"success"}""")
                client.setOrganizationProfile(current, next)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals(body, java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            patch(current.copy(name = "New team"), "name=New team")
            patch(current.copy(description = ""), "description=")
            patch(current.copy(name = "Team", description = "**Hello**\nA + B"), "name=Team&description=**Hello**\nA + B")
            patch(current.copy(type = OrganizationType.CommercialEducation), "org_type=35")
            patch(current.copy(type = OrganizationType.Other, description = ""), "description=&org_type=1000")
            patch(current.copy(directoryConsent = true), "want_advertise_in_communities_directory=true")
            patch(current.copy(directoryConsent = true, type = OrganizationType.Community), "org_type=90&want_advertise_in_communities_directory=true")
            server.reply(queue); server.reply(fixture("organization-profile-events")); server.reply("{}")
            val events = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.OrganizationProfileChanged in events)
        }
    }

    @Test fun `communities directory requires explicit consent metadata and refreshes independently of profile text`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): OrganizationProfile {
                server.reply(snapshot); server.reply("{}")
                val value = requireNotNull(client.organizationDefaults().profile)
                repeat(2) { server.takeRequest() }
                return value
            }
            assertNull(load(queue.replace("525", "128")).directoryConsent)
            assertNull(load(queue.replace("realm_want_advertise", "ignored")).directoryConsent)
            for (bad in listOf("null", "0", "\"true\"", "{}"))
                assertNull(load(queue.replace("directory\":false", "directory\":$bad")).directoryConsent)
            val allowed = load(queue.replace("525", "129").replace("directory\":false", "directory\":true"))
            assertEquals(true, allowed.directoryConsent)
            server.reply("""{"result":"success"}""")
            client.setOrganizationProfile(allowed, allowed.copy(directoryConsent = false))
            assertEquals("want_advertise_in_communities_directory=false", server.takeRequest().body!!.utf8())
            server.reply(queue); server.reply(fixture("community-directory-events")); server.reply("{}")
            val update = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.OrganizationProfileChanged in update)
            assertFalse(Change.Joining in update || Change.OrganizationPermissions in update)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val original = demo.organizationDefaults()
        val before = requireNotNull(original.profile)
        val consent = before.copy(directoryConsent = true)
        demo.setOrganizationProfile(before, consent)
        val changed = demo.organizationDefaults()
        assertEquals(consent, changed.profile)
        assertEquals(original.permissions, changed.permissions); assertEquals(original.joining, changed.joining)
        demo.setOrganizationProfile(consent, before)
        assertEquals(before, demo.organizationDefaults().profile)
    }

    @Test fun `notification settings parse strict flags weekday and version and patch exactly one field`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): OrganizationDefaults {
                server.reply(snapshot); server.reply("{}")
                val value = client.organizationDefaults()
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            val before = NotificationPolicy(false, DayOfWeek.TUESDAY, true, false)
            assertEquals(before, load(queue).notifications)
            assertEquals(before.copy(encryptedPush = null), load(queue.replace("525", "408")).notifications)
            assertEquals(before, load(queue.replace("525", "409")).notifications)
            assertNull(load(queue.replace("realm_digest_emails_enabled", "absent")
                .replace("email_notifications\":true", "email_notifications\":1")
                .replace("push_notifications\":false", "push_notifications\":\"false\"")).notifications)
            for (day in listOf("-1", "7", "null", "\"0\"", "true")) {
                assertNull(load(queue.replace("digest_weekday\":1", "digest_weekday\":$day")).notifications?.day)
            }
            val restricted = load(queue.replace("email_notifications\":true", "email_notifications\":false"))
            assertFalse(restricted.newUsers.available(Preference.EmailPreview))
            assertFalse(restricted.newUsers.available(Preference.Digest))
            val enabled = load(queue.replace("digest_emails_enabled\":false", "digest_emails_enabled\":true"))
            assertTrue(enabled.newUsers.available(Preference.EmailPreview))
            assertTrue(enabled.newUsers.available(Preference.Digest))
            suspend fun write(from: NotificationPolicy, to: NotificationPolicy, expected: String) {
                server.reply("""{"result":"success"}""")
                client.setNotificationPolicy(from, to, 525)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals(expected, request.body!!.utf8())
            }
            val active = requireNotNull(enabled.notifications)
            write(before, active, "digest_emails_enabled=true")
            write(active, active.copy(day = DayOfWeek.MONDAY), "digest_weekday=0")
            write(active, active.copy(day = DayOfWeek.SUNDAY), "digest_weekday=6")
            write(before, before.copy(emailContent = false), "message_content_allowed_in_email_notifications=false")
            write(before, before.copy(encryptedPush = true), "require_e2ee_push_notifications=true")
            val requests = server.requestCount
            assertTrue(runCatching { client.setNotificationPolicy(before, before.copy(encryptedPush = true), 408) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.setNotificationPolicy(before, active.copy(emailContent = false), 525) }.exceptionOrNull() is IllegalArgumentException)
            assertEquals(requests, server.requestCount)
            server.reply("""{"result":"success","ignored_parameters_unsupported":["digest_weekday"]}""")
            assertTrue(runCatching { client.setNotificationPolicy(active, active.copy(day = DayOfWeek.FRIDAY), 525) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `realm policy updates refresh administration and restrict personal email options without resetting preferences`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue")); server.reply(fixture("notification-policy-events")); server.reply("{}")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
            val options = requireNotNull(initial.filterIsInstance<Change.Preferences>().single().notifications)
            assertTrue(options.digest && options.emailContent)
            val delta = updates.filterIsInstance<Change.Preferences>().single()
            assertTrue(Change.UserDefaults in updates)
            assertEquals(options.copy(digest = false, emailContent = false), delta.notifications)
            assertTrue(delta.values.isEmpty())
        }
    }

    @Test fun `demo policy restores the existing defaults after restrictions are lifted`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val defaults = demo.organizationDefaults()
        val start = requireNotNull(defaults.notifications)
        val hidden = start.copy(emailContent = false)
        val off = hidden.copy(digests = false)
        demo.setNotificationPolicy(start, hidden, defaults.level)
        demo.setNotificationPolicy(hidden, off, defaults.level)
        val restricted = demo.organizationDefaults().newUsers
        assertFalse(restricted.available(Preference.Digest) || restricted.available(Preference.EmailPreview))
        demo.setNotificationPolicy(off, hidden, defaults.level)
        demo.setNotificationPolicy(hidden, start, defaults.level)
        assertEquals(defaults.newUsers, demo.organizationDefaults().newUsers)
    }

    @Test fun `default avatar sources accept only supported codes and change one organization field`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): DefaultAvatar? {
                server.reply(snapshot); server.reply("{}")
                val value = client.organizationDefaults().defaultAvatar
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            assertNull(load(queue.replace("525", "455")))
            assertNull(load(queue.replace("realm_default_avatar_source", "other")))
            for (invalid in listOf("\"U\"", "\"g\"", "null", "1", "{}")) assertNull(load(queue.replace("\"J\"", invalid)))
            assertTrue(runCatching { client.setDefaultAvatar(DefaultAvatar.Gravatar, 455) }.exceptionOrNull() is IllegalArgumentException)
            for ((code, source) in mapOf("J" to DefaultAvatar.Jdenticon, "G" to DefaultAvatar.Gravatar)) {
                assertEquals(source, load(queue.replace("525", "456").replace("\"J\"", "\"$code\"")))
                server.reply("""{"result":"success"}""")
                client.setDefaultAvatar(source, 456)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("default_avatar_source=$code", request.body!!.utf8())
            }
            server.reply(queue); server.reply(fixture("default-avatar-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.UserDefaults in changes)
            assertFalse(changes.any { it is Change.AvatarSettings || it is Change.AccountPolicy })
        }
    }

    @Test fun `demo picture defaults leave user identity settings and personal details intact`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = demo.organizationDefaults()
        val account = demo.myAccount()
        assertEquals(DefaultAvatar.Jdenticon, before.defaultAvatar)
        demo.setDefaultAvatar(DefaultAvatar.Gravatar, before.level)
        assertEquals(before.copy(defaultAvatar = DefaultAvatar.Gravatar), demo.organizationDefaults())
        assertEquals(account, demo.myAccount())
    }

    @Test fun `identity policies respect server locks strict booleans and the unique name feature level`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): Map<IdentityRule, IdentityPolicy> {
                server.reply(snapshot); server.reply("{}")
                val rules = client.organizationDefaults().identity
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return rules
            }
            assertEquals(IdentityRule.entries.associateWith { IdentityPolicy.Off }, load(queue.replace("525", "246")))
            val locked = load(queue.replace("525", "245").replace("server_name_changes_disabled\":false", "server_name_changes_disabled\":true")
                .replace("realm_avatar_changes_disabled\":false", "realm_avatar_changes_disabled\":\"true\"")
                .replace("realm_email_changes_disabled\":false", "realm_email_changes_disabled\":true"))
            assertEquals(mapOf(IdentityRule.Name to IdentityPolicy.ServerRequired, IdentityRule.Email to IdentityPolicy.On), locked)
            assertNull(load(queue.replace("server_avatar_changes_disabled", "other"))[IdentityRule.Picture])
            assertTrue(runCatching { client.setIdentityRule(IdentityRule.UniqueNames, true, 245) }.exceptionOrNull() is IllegalArgumentException)
            val fields = mapOf(IdentityRule.Name to "name_changes_disabled", IdentityRule.Email to "email_changes_disabled",
                IdentityRule.Picture to "avatar_changes_disabled", IdentityRule.UniqueNames to "require_unique_names")
            for ((rule, key) in fields) for (value in listOf(true, false)) {
                server.reply("""{"result":"success"}""")
                client.setIdentityRule(rule, value, 246)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("$key=$value", request.body!!.utf8())
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["require_unique_names"]}""")
            assertTrue(runCatching { client.setIdentityRule(IdentityRule.UniqueNames, true, 246) }.exceptionOrNull() is ChatFailure)
            server.reply(queue.replace("\"last_event_id\":3", "\"last_event_id\":3,\"max_avatar_file_size_mib\":5"))
            server.reply(fixture("organization-identity-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.IdentityRules in changes)
            assertTrue(Change.AvatarSettings(5, true) in changes)
            val account = changes.filterIsInstance<Change.AccountPolicy>().single().rules
            assertEquals(true, account.nameRestricted)
            assertEquals(true, account.emailRestricted)
        }
    }

    @Test fun `demo identity restrictions preserve admin access and reject duplicate names only while required`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val level = demo.organizationDefaults().level
        for (rule in IdentityRule.entries) demo.setIdentityRule(rule, true, level)
        assertEquals(IdentityRule.entries.associateWith { IdentityPolicy.On }, demo.organizationDefaults().identity)
        val changes = demo.changes().first()
        assertTrue(Change.AvatarSettings(5, true) in changes)
        val rules = changes.filterIsInstance<Change.AccountPolicy>().single().rules
        assertEquals(true, rules.nameRestricted)
        assertTrue(rules.allows(demo.myAccount(), AccountField.Name))
        assertEquals("New admin", demo.changeName("New admin").person.name)
        val duplicate = "ＭAYA chen"
        assertEquals(Problem.Rejected, (runCatching { demo.changeName(duplicate) }.exceptionOrNull() as ChatFailure).problem)
        assertEquals("New admin", demo.myAccount().person.name)
        demo.setIdentityRule(IdentityRule.UniqueNames, false, level)
        assertEquals(duplicate, demo.changeName(duplicate).person.name)
    }

    @Test fun `organization type requires a supported integer and refreshes the profile independently of its text`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(data: String): OrganizationType? {
                server.reply(data); server.reply("{}")
                val profile = requireNotNull(client.organizationDefaults().profile)
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return profile.type
            }
            fun withType(value: String) = queue.replace("\"realm_org_type\":10", "\"realm_org_type\":$value")
            assertNull(load(queue.replace("525", "127")))
            assertNull(load(queue.replace("realm_org_type", "unrelated")))
            for (value in listOf("null", "true", "\"10\"", "101")) assertNull(load(withType(value)))
            assertEquals(OrganizationType.Unspecified, load(withType("0").replace("525", "128")))
            assertEquals(OrganizationType.NonprofitEducation, load(withType("30")))
            assertEquals(OrganizationType.CommercialEducation, load(withType("35")))
            server.reply(queue); server.reply(fixture("organization-type-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.OrganizationProfileChanged in changes)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val before = requireNotNull(demo.organizationDefaults().profile)
        val next = before.copy(type = OrganizationType.Research)
        demo.setOrganizationProfile(before, next)
        assertEquals(next, demo.organizationDefaults().profile)
    }

    @Test fun `message preview controls use supported settings only and coalesce live size and image changes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(data: String): PreviewSettings? {
                server.reply(data); server.reply("{}")
                val value = client.organizationDefaults().previews
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            val initial = PreviewSettings(true, true, PreviewSize.Normal)
            assertEquals(initial, load(queue))
            assertEquals(initial.copy(size = null), load(queue.replace("525", "468")))
            assertEquals(initial.copy(size = null), load(queue.replace(":100,", ":175,")))
            assertEquals(initial.copy(images = null), load(queue.replace("server_inline_image_preview\":true", "server_inline_image_preview\":false")))
            assertNull(load(queue.replace("525", "468").replace("server_inline_image_preview", "missing")
                .replace("realm_inline_url_embed_preview\":true", "realm_inline_url_embed_preview\":\"true\"")))
            for ((next, body) in listOf(initial.copy(images = false) to "inline_image_preview=false",
                initial.copy(websites = false) to "inline_url_embed_preview=false", initial.copy(size = PreviewSize.Large) to "media_preview_size=150")) {
                server.reply("""{"result":"success"}""")
                client.setPreviews(initial, next, 469)
                val patch = server.takeRequest()
                assertEquals("PATCH", patch.method)
                assertEquals("/api/v1/realm", patch.url.encodedPath)
                assertEquals(body, patch.body!!.utf8())
            }
            assertTrue(runCatching { client.setPreviews(initial, initial.copy(size = PreviewSize.Double), 468) }.isFailure)
            server.reply(queue); server.reply(fixture("preview-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(Change.Previews(), changes.first().filterIsInstance<Change.Previews>().single())
            assertEquals(Change.Previews(false, PreviewSize.Double), changes.last().filterIsInstance<Change.Previews>().single())
        }
    }

    @Test fun `GIF policies use the server rating IDs and feature specific names on registration update and write`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val current = fixture("gif-queue")
            suspend fun load(data: String): GifPolicy? {
                server.reply(data); server.reply("{}")
                val policy = client.organizationDefaults().gifs
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return policy
            }
            assertNull(load(current.replace("\"id\": 4", "\"id\": 1")))
            assertNull(load(current.replace("\"id\": 1", "\"id\": \"1\"")))
            assertNull(load(current.replace("disabled", "unknown")))
            assertNull(load(current.replace("530", "452")))
            for ((level, field, options) in listOf(Triple(55, "giphy_rating", "giphy_rating_options"),
                Triple(442, "giphy_rating", "gif_rating_options"), Triple(453, "gif_rating_policy", "gif_rating_policy_options"))) {
                val data = current.replace("530", level.toString()).replace("gif_rating_policy_options", options)
                    .replace("realm_gif_rating_policy", "realm_$field").replace("\"id\": 3", "\"id\": 9")
                val policy = requireNotNull(load(data))
                assertEquals(GifRating.G, policy.current)
                server.reply("""{"result":"success"}""")
                client.setGifRating(policy, GifRating.PG13, level)
                val update = server.takeRequest()
                assertEquals("PATCH", update.method)
                assertEquals("/api/v1/realm", update.url.encodedPath)
                assertEquals("$field=9", update.body!!.utf8())
                server.reply(data); server.reply(fixture("gif-events").replace("gif_rating_policy", field)); server.reply("{}")
                val events = withTimeout(5_000) { client.changes().take(2).toList() }
                assertTrue(Change.GifSettings in events.last())
                repeat(3) { server.takeRequest() }
            }
        }
    }

    @Test fun `organization code settings require complete snapshots and send only reviewed fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("playground-queue")
            suspend fun settings(data: String): CodeSettings? {
                server.reply(data)
                server.reply("{}")
                val value = client.organizationDefaults().code
                assertTrue(server.takeRequest().body!!.utf8().contains("realm_playgrounds"))
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            assertNull(settings(queue.replace("530", "195")))
            assertNull(settings(queue.replace("realm_default_code_block_language", "unknown")))
            assertNull(settings(queue.replace("url_template", "url_prefix")))
            val code = requireNotNull(settings(queue))
            assertEquals("northquery", code.defaultTag)
            val lab = code.sites.first()
            server.reply(fixture("playground-created"))
            assertEquals(22L, client.changeCodeSettings(CodeChange.Add(lab.copy(id = 0, name = "Other lab"))))
            val create = server.takeRequest()
            assertEquals("POST", create.method)
            assertEquals("/api/v1/realm/playgrounds", create.url.encodedPath)
            assertEquals("name=Other lab&pygments_language=Bash&url_template=https://lab.example.org/run{?code}",
                java.net.URLDecoder.decode(create.body!!.utf8(), "UTF-8"))
            for (tag in listOf("py3", "")) {
                server.reply("""{"result":"success"}""")
                client.changeCodeSettings(CodeChange.Default(tag))
                val update = server.takeRequest()
                assertEquals("PATCH", update.method)
                assertEquals("/api/v1/realm", update.url.encodedPath)
                assertEquals("default_code_block_language=$tag", update.body!!.utf8())
            }
            server.reply("""{"result":"success"}""")
            client.changeCodeSettings(CodeChange.Remove(lab))
            val remove = server.takeRequest()
            assertEquals("DELETE", remove.method)
            assertEquals("/api/v1/realm/playgrounds/9", remove.url.encodedPath)
            assertEquals("", remove.body?.utf8().orEmpty())
        }
    }

    @Test fun `demo untagged code inherits the default until removal resets it even with another provider`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val site = demo.organizationDefaults().code!!.sites.last()
        val id = demo.changeCodeSettings(CodeChange.Add(site.copy(id = 0, name = "New lab")))
        demo.changeCodeSettings(CodeChange.Default(site.language))
        val body = "```\nselect\n```"
        assertTrue(demo.render(body).contains("data-code-language=\"northquery\""))
        assertTrue(demo.render("```py3\npass\n```").contains("data-code-language=\"Python\""))
        demo.changeCodeSettings(CodeChange.Remove(site))
        val settings = demo.organizationDefaults().code!!
        assertEquals(id, settings.sites.last().id)
        assertEquals("", settings.defaultTag)
        assertFalse(demo.render(body).contains("northquery"))
    }

    @Test fun `playground registration and the last replacement event control the available destinations`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("playground-queue"))
            server.reply(fixture("playground-events"))
            server.reply("{}")
            val events = withTimeout(5_000) { client.changes().take(2).toList() }
            assertTrue(Change.UserDefaults in events.last())
            assertTrue(Change.CodeDefault("northquery") in events.first())
            assertTrue(Change.CodeDefault("") in events.last())
            val snapshots = events.map { it.filterIsInstance<Change.Playgrounds>().single().items }
            val choices = snapshots.first().filter { it.language == "Bash" }
            assertEquals(listOf("Shell lab", "Shell notebook"), choices.map { it.name })
            assertEquals("https://notebook.example.org/#source=echo%20hi", choices.last().url(Block.Code("Bash", "echo hi")))
            assertTrue(snapshots.last().isEmpty())
            val registration = server.takeRequest().body!!.utf8()
            assertTrue(registration.substringBefore("fetch_event_types").contains("realm_playgrounds"))
            assertTrue(registration.substringAfter("fetch_event_types").contains("realm_playgrounds"))
        }
    }

    @Test fun `linkifier routes preserve server order, gate reverse fields and clear removed templates`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("linkifier-queue"))
            server.reply(fixture("linkifier-events"))
            server.reply("""{"result":"success"}""")
            val snapshots = withTimeout(5_000) { client.changes().take(2).toList() }.map { it.filterIsInstance<Change.Linkifiers>().single().items }
            assertEquals(listOf(8L, 2L), snapshots.first().map { it.id })
            assertEquals(snapshots.first().drop(1), snapshots.last())
            val registration = server.takeRequest().body!!.utf8()
            assertTrue(registration.substringBefore("fetch_event_types").contains("realm_linkifiers"))
            assertTrue(registration.substringAfter("fetch_event_types").contains("realm_linkifiers"))
            assertTrue(registration.contains("linkifier_url_template"))
            repeat(2) { server.takeRequest() }
            server.reply(fixture("linkifiers"))
            val (first, second) = client.linkifiers()
            assertEquals(8L, first.id)
            assertEquals(2L, second.id)
            assertEquals(listOf("https://old.example.org/tasks/{id}"), first.rule.alternatives)
            assertEquals("/api/v1/realm/linkifiers", server.takeRequest().url.encodedPath)
            fun request(method: String, path: String, body: String) {
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/realm/$path", request.url.encodedPath)
                assertNull(request.url.query)
                assertEquals(body, java.net.URLDecoder.decode(request.body?.utf8().orEmpty(), "UTF-8"))
            }
            val success = """{"result":"success"}"""
            server.reply(fixture("linkifier-created"))
            assertEquals(9L, client.changeLinkifiers(LinkifierChange.Write(null, first.rule), 478))
            request("POST", "filters", "pattern=#(?P<id>[0-9]+)&url_template=https://issues.example.org/{id}&example_input=#123" +
                "&reverse_template=#{id}&alternative_url_templates=[\"https://old.example.org/tasks/{id}\"]")
            for ((level, extra) in listOf(470 to "", 471 to "&example_input=&reverse_template=", 478 to "&example_input=&reverse_template=&alternative_url_templates=[]")) {
                server.reply(success)
                client.changeLinkifiers(LinkifierChange.Write(8, second.rule), level)
                request("PATCH", "filters/8", "pattern=DOC-(?P<id>[0-9]+)&url_template=https://docs.example.org/{id}$extra")
            }
            server.reply(success)
            client.changeLinkifiers(LinkifierChange.Order(listOf(2, 8)), 202)
            request("PATCH", "linkifiers", "ordered_linkifier_ids=[2,8]")
            server.reply(success)
            client.changeLinkifiers(LinkifierChange.Remove(2), 478)
            request("DELETE", "filters/2", "")
            server.reply("""{"result":"success","id":11,"ignored_parameters_unsupported":["alternative_url_templates"]}""")
            assertTrue(runCatching { client.changeLinkifiers(LinkifierChange.Write(null, first.rule), 478) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `onboarding sends sparse settings, tests Markdown and fetches only the returned direct message`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for (level in listOf(415, 416)) {
                server.reply(fixture("welcome-queue").replace("416", level.toString()))
                server.reply("""{"result":"success"}""")
                val settings = client.organizationDefaults().welcome
                assertEquals(true, settings.emails)
                assertEquals(if (level >= 416) "Welcome to **Northstar**!" else null, settings.message)
                server.takeRequest()
                assertEquals("DELETE", server.takeRequest().method)
            }
            server.reply(fixture("welcome-queue"))
            server.reply(fixture("welcome-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.Onboarding in changes)
            repeat(3) { server.takeRequest() }
            for ((changes, expected) in listOf(WelcomeSettings(false) to "send_welcome_emails=false",
                WelcomeSettings(message = "") to "welcome_message_custom_text=",
                WelcomeSettings(true, "A & B") to "send_welcome_emails=true&welcome_message_custom_text=A+%26+B")) {
                server.reply("""{"result":"success"}""")
                client.setWelcome(changes)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals(expected, request.body!!.utf8())
            }
            server.reply(fixture("welcome-test"))
            val id = client.sendWelcomeTest("Welcome to **Northstar**!")
            val post = server.takeRequest()
            assertEquals("POST", post.method)
            assertEquals("/api/v1/realm/test_welcome_bot_custom_message", post.url.encodedPath)
            assertNull(post.url.query)
            assertEquals("welcome_message_custom_text=Welcome to **Northstar**!", java.net.URLDecoder.decode(post.body!!.utf8(), "UTF-8"))
            server.reply(fixture("welcome-dm"))
            assertEquals("Welcome to Northstar!", client.welcomeTestBody(id).preview)
            assertEquals("/api/v1/messages/215", server.takeRequest().url.encodedPath)
            server.reply(fixture("welcome-dm"))
            assertTrue(runCatching { client.welcomeTestBody(id + 1) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `organization retention releases snapshot queues and writes only the reviewed default`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            for (valid in listOf(true, false)) {
                server.reply(if (valid) fixture("retention-queue") else """{"queue_id":"retention","realm_plan_type":3,"zulip_feature_level":510}""")
                server.reply("""{"result":"success"}""")
                if (valid) assertEquals(RetentionPolicy(MessageRetention.Forever, true), client.organizationDefaults().retention)
                else assertEquals(Problem.Server, (runCatching { client.organizationDefaults() }.exceptionOrNull() as ChatFailure).problem)
                val request = server.takeRequest()
                assertEquals("/api/v1/register", request.url.encodedPath)
                assertTrue(request.body!!.utf8().contains("fetch_event_types=%5B%22realm%22%2C%22realm_user_settings_defaults%22%2C%22realm_playgrounds%22%5D"))
                val cleanup = server.takeRequest()
                assertEquals("DELETE", cleanup.method)
                assertEquals("queue_id=retention", cleanup.body!!.utf8())
            }
            server.reply(fixture("organization-retention"))
            client.setOrganizationRetention(MessageRetention.Days(30))
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/v1/realm", patch.url.encodedPath)
            assertEquals("message_retention_days=30", patch.body!!.utf8())
            server.reply("""{"result":"success","ignored_parameters_unsupported":["message_retention_days"]}""")
            val failure = runCatching { client.setOrganizationRetention(MessageRetention.Forever) }.exceptionOrNull()
            assertEquals(Problem.Server, (failure as ChatFailure).problem)
            assertEquals("message_retention_days=%22unlimited%22", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `read receipt access and new user defaults use distinct snapshots events and sparse writes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            for ((level, size) in listOf(95 to 0, 96 to 1, 105 to 4, 137 to 5, 253 to 6)) {
                server.reply(queue.replace("525", level.toString()))
                server.reply("""{"result":"success"}""")
                val settings = client.organizationDefaults().privacy
                assertEquals(size, settings.size)
                assertEquals(true.takeIf { level >= 137 }, settings[OrganizationPrivacy.ReceiptAccess])
                assertEquals(false.takeIf { level >= 105 }, settings[OrganizationPrivacy.ShareReceipts])
                server.takeRequest()
                assertEquals("DELETE", server.takeRequest().method)
            }
            server.reply(queue)
            server.reply(fixture("organization-privacy-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(Change.UserDefaults in changes)
            assertFalse(changes.filterIsInstance<Change.MessageRules>().single().policy.receipts)
            assertTrue(changes.none { it is Change.PrivacySettings })
            assertTrue(server.takeRequest().body!!.utf8().substringBefore("fetch_event_types").contains("realm_user_settings_defaults"))
            repeat(2) { server.takeRequest() }
            for ((key, property) in mapOf(OrganizationPrivacy.ShareReceipts to "send_read_receipts",
                OrganizationPrivacy.ReceiptAccess to "enable_read_receipts", OrganizationPrivacy.DirectTyping to "send_private_typing_notifications",
                OrganizationPrivacy.ChannelTyping to "send_stream_typing_notifications", OrganizationPrivacy.ReceiveTyping to "receives_typing_notifications",
                OrganizationPrivacy.Presence to "presence_enabled")) {
                server.reply("""{"result":"success"}""")
                client.setOrganizationPrivacy(key, false)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals(if (key == OrganizationPrivacy.ReceiptAccess) "/api/v1/realm" else "/api/v1/realm/user_settings_defaults", request.url.encodedPath)
                assertEquals("$property=false", request.body!!.utf8())
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["send_read_receipts"]}""")
            assertTrue(runCatching { client.setOrganizationPrivacy(OrganizationPrivacy.ShareReceipts, true) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `new user defaults use their own choices and sparse versioned fields distinct from personal preferences`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val personal = server.registerLevel(client, 525)
            server.reply(fixture("organization-privacy-queue"))
            server.reply("{}")
            val initial = client.organizationDefaults().newUsers
            repeat(2) { server.takeRequest() }
            assertEquals(Setting.Home.Recent, personal.values[Preference.HomeView])
            assertEquals(Setting.Home.Combined, initial.home)
            assertEquals(Setting.TopicOrder.ResolvedLast, initial.topicOrder)
            assertEquals(Setting.EmailAudience.Admins, initial.emailAudience)
            assertEquals(listOf(Setting.EmojiSet.Twitter, Setting.EmojiSet.Text), initial.emojiChoices)
            assertFalse(initial.accepts(Preference.EmojiSet, Setting.EmojiSet.Google))
            assertFalse(initial.available(Preference.Digest))
            assertTrue(initial.available(Preference.DirectPush))
            assertFalse(initial.accepts(Preference.DesktopSound, Setting.Sound("upstairs")))
            suspend fun change(key: Preference, value: Setting, body: String) {
                server.reply("""{"result":"success"}""")
                client.setUserDefault(key, value)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm/user_settings_defaults", request.url.encodedPath)
                assertEquals(body, request.body!!.utf8())
            }
            change(Preference.EmojiSet, Setting.EmojiSet.Text, "emojiset=text")
            change(Preference.HomeView, Setting.Home.Recent, "web_home_view=recent")
            change(Preference.DirectPush, Setting.Toggle(false), "enable_offline_push_notifications=false")
            change(Preference.ResolutionNotices, Setting.Policy.Never, "resolved_topic_notice_auto_read_policy=never")
            change(Preference.EmailDelay, Setting.Delay(480), "email_notifications_batching_period_seconds=480")
            server.reply("""{"result":"success","ignored_parameters_unsupported":["notification_sound"]}""")
            assertTrue(runCatching { client.setUserDefault(Preference.DesktopSound, Setting.Sound("zulip")) }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            server.registerLevel(client, 218)
            change(Preference.HomeView, Setting.Home.Recent, "default_view=recent_topics")
            val before = server.requestCount
            for (key in listOf(Preference.ProfileZone, Preference.LoginEmails, Preference.Marketing, Preference.TopicOrder, Preference.SuggestZone)) {
                assertTrue(runCatching { client.setUserDefault(key, personal.values.getValue(key)) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(before, server.requestCount)
        }
    }

    @Test fun `switching sync off and on in one poll still invalidates server draft ids`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("draft-sync-reset"))
            server.reply("{}")
            val update = withTimeout(5_000) { client.changes().take(2).toList().last() }.filterIsInstance<Change.Preferences>().single()
            assertEquals(Setting.Toggle(true), update.values[Preference.DraftSync])
            assertTrue(update.draftsCleared)
        }
    }

    @Test fun `private export consent follows user settings events and writes only the signed in account`() = runBlocking {
        val key = Preference.PrivateExport
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("{}")
            val values = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values[key] }
            assertEquals(listOf(Setting.Toggle(false), Setting.Toggle(true)), values)
            repeat(3) { server.takeRequest() }
            for (allowed in listOf(false, true)) {
                server.reply("""{"result":"success"}""")
                client.setPreference(key, Setting.Toggle(allowed))
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/settings", request.url.encodedPath)
                assertEquals("allow_private_data_export=$allowed", request.body!!.utf8())
            }
            assertTrue(runCatching { client.setUserDefault(key, Setting.Toggle(true)) }.exceptionOrNull() is ChatFailure)
            server.registerLevel(client, 292)
            assertTrue(runCatching { client.setPreference(key, Setting.Toggle(true)) }.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `draft sync is a personal live setting and the new user default does not delete existing drafts`() = runBlocking {
        val key = Preference.DraftSync
        val off = Setting.Toggle(false)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply(fixture("preferences-events"))
            server.reply("{}")
            val (initial, updates) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.Preferences>().single().values }
            repeat(3) { server.takeRequest() }
            assertEquals(Setting.Toggle(true), initial[key])
            assertEquals(off, updates[key])
            server.reply("""{"result":"success"}""")
            client.setPreference(key, off)
            val request = server.takeRequest()
            assertEquals("/api/v1/settings", request.url.encodedPath)
            assertEquals("enable_drafts_synchronization=false", request.body!!.utf8())
            server.registerLevel(client, 86)
            assertTrue(runCatching { client.setPreference(key, off) }.exceptionOrNull() is ChatFailure)
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        demo.save(SavedText.Draft(null, "unsent", null, 123))
        demo.save(SavedText.Snippet(null, "hello", "Greeting"))
        demo.setUserDefault(key, off)
        assertEquals("unsent", demo.saved(CollectionKind.Drafts).single().text)
        demo.setPreference(key, off)
        assertTrue(runCatching { demo.saved(CollectionKind.Drafts) }.exceptionOrNull() is ChatFailure)
        demo.setPreference(key, Setting.Toggle(true))
        assertTrue(demo.saved(CollectionKind.Drafts).isEmpty())
        assertEquals("hello", demo.saved(CollectionKind.Snippets).single().text)
    }

    @Test fun `demo personal and new account defaults diverge without overwriting each other`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val home = Preference.HomeView
        demo.setUserDefault(home, Setting.Home.Inbox)
        assertEquals(Setting.Home.Recent, demo.changes().first().filterIsInstance<Change.Preferences>().single().values[home])
        demo.setPreference(home, Setting.Home.Combined)
        assertEquals(Setting.Home.Inbox, demo.organizationDefaults().newUsers.home)
        assertFalse(demo.organizationDefaults().newUsers.available(Preference.LoginEmails))
    }

    @Test fun `demo new user sharing defaults do not override existing accounts or global access`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        demo.setOrganizationPrivacy(OrganizationPrivacy.ShareReceipts, false)
        assertTrue(1L in demo.readers(105))
        demo.setOrganizationPrivacy(OrganizationPrivacy.ReceiptAccess, false)
        assertTrue(runCatching { demo.readers(105) }.exceptionOrNull() is ChatFailure)
        assertFalse(demo.changes().first().filterIsInstance<Change.MessageRules>().single().policy.receipts)
        demo.setOrganizationPrivacy(OrganizationPrivacy.ReceiptAccess, true)
        assertTrue(1L in demo.readers(105))
        assertEquals(false, demo.organizationDefaults().privacy[OrganizationPrivacy.ShareReceipts])
    }

    @Test fun `retention snapshots and events distinguish missing, inherited, forever and fixed day periods`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("retention-queue"))
            server.reply(fixture("retention-events"))
            server.reply("""{"result":"success"}""")
            val updates = withTimeout(5_000) { client.changes().take(2).toList() }
            assertTrue(Change.Retention(RetentionPolicy(MessageRetention.Forever, true)) in updates.first())
            assertTrue(Change.Retention(RetentionPolicy(MessageRetention.Days(30), false)) in updates.last())
            assertTrue(Change.Channels in updates.last())
            repeat(3) { server.takeRequest() }
            server.reply(fixture("stream-info"))
            assertNull(client.channelInfo(70).retention)
            server.takeRequest()
            server.reply(fixture("channel-retention"))
            val rows = client.discover()
            assertEquals(listOf(MessageRetention.Inherit, MessageRetention.Forever, MessageRetention.Days(7)), rows.map { it.retention })
            server.takeRequest()
            val expected = listOf("%22realm_default%22", "%22unlimited%22", "7")
            for ((i, row) in rows.withIndex()) {
                server.reply("""{"result":"success"}""")
                client.editChannel(row.copy(retention = MessageRetention.Days(60)), row)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/streams/${row.channel.id}", request.url.encodedPath)
                assertEquals("message_retention_days=${expected[i]}", request.body!!.utf8())
                server.reply(fixture("channel-created"))
                client.createChannel(NewChannel("Reports", retention = row.retention!!))
                val body = server.takeRequest().body!!.utf8()
                if (i == 0) assertFalse("message_retention_days" in body)
                else assertTrue(body.endsWith("&message_retention_days=${expected[i]}"))
            }
        }
    }

    @Test fun `demo previews match sends and edits after a channel returns to inheritance`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        demo.changeCodeSettings(CodeChange.Default("kotlin"))
        val channel = demo.createChannel(NewChannel("Queries", codeTag = "py3"))
        assertEquals("py3", demo.subscriptions().single { it.channel == channel }.codeTag)
        val thread = Conversation.Thread(channel, "Review")
        val body = "```\npass\n```"
        val preview = demo.renderAt(body, thread)
        assertTrue(preview.contains("data-code-language=\"Python\""))
        assertTrue(demo.renderAt(body, Conversation.Direct.of(listOf(demo.me), demo.me)).contains("Kotlin"))
        assertTrue(demo.renderAt("```rust\nlet x = 1;\n```", thread).contains("Rust"))
        val id = demo.send(thread, body)
        assertEquals(preview, demo.messages(Feed.Chat(thread)).messages.single().html)
        val info = demo.channelInfo(channel.id)
        demo.editChannel(info, info.copy(codeTag = ""))
        assertEquals("", demo.subscriptions().single { it.channel == channel }.codeTag)
        assertEquals(preview, demo.messages(Feed.Chat(thread)).messages.single().html)
        val edit = "```\nval a = 0\n```"
        demo.change(id, MessageChange.Edit(body, edit))
        val edited = demo.messages(Feed.Chat(thread)).messages.single().html
        assertTrue(edited.contains("Kotlin"))
        assertEquals(demo.renderAt(edit, thread), edited)
    }

    @Test fun `website previews opt in at 513 and only valid embed updates reach the composer`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val source = "https://example.com/"
            for (level in listOf(512, 513)) {
                server.registerLevel(client, level)
                server.reply(fixture("rendered"))
                client.renderPreview(source, null)
                val request = server.takeRequest()
                assertEquals("/api/v1/messages/render", request.url.encodedPath)
                assertEquals("content=$source" + if (level == 513) "&populate_url_embed_data=true" else "",
                    java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            server.reply(fixture("rendered"))
            client.render(source)
            assertFalse(server.takeRequest().body!!.utf8().contains("populate_url_embed_data"))
            server.reply(fixture("preferences-queue")); server.reply(fixture("url-embed-events")); server.reply("{}")
            val batch = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(server.takeRequest().body!!.utf8().contains("url_embed_data"))
            repeat(2) { server.takeRequest() }
            val update = batch.single() as Change.UrlEmbed
            assertEquals(source, update.source)
            val card = MessageBody(update.html).blocks.filterIsInstance<Block.LinkPreview>().single()
            assertEquals("Example Domain", card.title)
            assertEquals(source, card.href)
            server.reply(fixture("channel-code")); server.reply(fixture("rendered"))
            client.renderPreview("$source\n```\npass\n```", Conversation.Thread(Channel(70, "research"), "Query"))
            server.takeRequest()
            val fields = server.takeRequest().body!!.utf8()
            assertTrue(fields.contains("populate_url_embed_data=true"))
            assertTrue(fields.contains("default_code_block_language=py3"))
        }
    }

    @Test fun `channel creation and reset use plain code tags and only an override changes the preview request`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(70, "research"), "Query")
            val text = "```\npass\n```"
            server.registerLevel(client, 529)
            server.reply(fixture("rendered"))
            client.renderAt(text, thread)
            assertFalse(server.takeRequest().body!!.utf8().contains("default_code_block_language"))
            server.registerLevel(client, 530)
            server.reply(fixture("subscriptions"))
            val subscriptions = client.subscriptions().associateBy { it.channel.id }
            server.takeRequest()
            assertEquals("kotlin", subscriptions.getValue(30L).codeTag)
            assertEquals("", subscriptions.getValue(20L).codeTag)
            val details = fixture("channel-code")
            server.reply(details)
            val info = client.channelInfo(70)
            server.takeRequest()
            assertEquals("py3", info.codeTag)
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.copy(codeTag = ""))
            val reset = server.takeRequest()
            assertEquals("PATCH", reset.method)
            assertEquals("/api/v1/streams/70", reset.url.encodedPath)
            assertEquals("default_code_block_language=", reset.body!!.utf8())
            for ((tag, source) in listOf("py3" to text, "" to text, "py3" to "    pass")) {
                server.reply(details.replace("py3", tag))
                server.reply(fixture("rendered"))
                client.renderAt(source, thread)
                assertEquals("/api/v1/streams/70", server.takeRequest().url.encodedPath)
                val preview = server.takeRequest()
                assertEquals("/api/v1/messages/render", preview.url.encodedPath)
                assertEquals("content=$source" + if (tag.isEmpty()) "" else "&default_code_block_language=py3",
                    java.net.URLDecoder.decode(preview.body!!.utf8(), "UTF-8"))
            }
            server.reply(fixture("channel-created"))
            client.createChannel(NewChannel("Queries", codeTag = "northquery"))
            val create = server.takeRequest()
            assertEquals("/api/v1/channels/create", create.url.encodedPath)
            assertTrue(create.body!!.utf8().contains("&default_code_block_language=northquery"))
        }
    }

    @Test fun `default push is separate from personal preferences and applied to first time subscribers only`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("stream-info"))
            val info = client.channelInfo(70)
            server.takeRequest()
            assertEquals(false, info.defaultPush)
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.copy(defaultPush = true))
            val toggle = server.takeRequest()
            assertEquals("PATCH", toggle.method)
            assertEquals("/api/v1/streams/70", toggle.url.encodedPath)
            assertEquals("default_push_notifications=true", toggle.body!!.utf8())
            server.reply(fixture("channel-created"))
            client.createChannel(NewChannel("Urgent", defaultPush = true))
            assertTrue(server.takeRequest().body!!.utf8().contains("&default_push_notifications=true"))
        }
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val research = client.channelInfo(70)
        client.editChannel(research, research.copy(defaultPush = true))
        client.subscribe(research.channel, true)
        suspend fun subscription() = client.subscriptions().single { it.channel.id == 70L }
        assertEquals(true, subscription().options.alerts[ChannelAlert.Push])
        client.updateOptions(subscription(), ChannelOptions(alerts = mapOf(ChannelAlert.Push to false)))
        client.subscribe(research.channel, false)
        client.subscribe(research.channel, true)
        assertEquals(false, subscription().options.alerts[ChannelAlert.Push])
        val before = client.subscriptions()
        val design = client.channelInfo(20)
        client.editChannel(design, design.copy(defaultPush = true))
        assertEquals(before, client.subscriptions())
    }

    @Test fun `channel information displays rendered links and keeps Markdown for editing`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("streams"))
            val discovered = client.discover()
            server.takeRequest()
            val research = discovered.single { it.channel.id == 70L }
            assertEquals("Discuss interviews and field notes with #design.", research.descriptionPreview)
            assertTrue(research.matches("field notes with #DESIGN"))
            assertEquals("Release announcements.", discovered.single { it.channel.id == 80L }.descriptionPreview)
            server.reply(fixture("stream-info"))
            val info = client.channelInfo(70)
            server.takeRequest()
            assertEquals(5, info.subscriberCount)
            assertEquals(research.descriptionPreview, info.descriptionPreview)
            assertEquals("Discuss **interviews** and field notes with #**design**.", info.description)
            val spans = (info.descriptionBody()!!.blocks.single() as Block.Paragraph).spans
            assertTrue(spans.single { it.text == "interviews" }.bold)
            assertEquals("/#narrow/channel/20-design", spans.single { it.text == "#design" }.href)
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.copy(description = "**Notes**"))
            assertEquals("description=**Notes**", java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8"))
        }
    }

    @Test fun `demo refreshes pinned links after editing and creating channels`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val design = client.channelInfo(20)
        val text = "#**design>Inbox layout@109**"
        client.editChannel(design, design.copy(description = text))
        val next = client.channelInfo(20)
        assertEquals(text, next.description)
        assertEquals("/#narrow/channel/20-design/topic/Inbox.20layout/near/109", next.descriptionBody()!!.previewRuns.single().href)
        val channel = client.createChannel(NewChannel("Guides", description = "Read #**design**"))
        assertEquals("Read #design", client.channelInfo(channel.id).descriptionPreview)
        assertEquals(1, client.channelInfo(channel.id).subscriberCount)
        client.editChannel(next, next.copy(description = ""))
        assertNull(client.channelInfo(20).descriptionBody())
    }

    @Test fun `channel edits send only changed settings and unarchive uses PATCH`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("stream-info"))
            val info = client.channelInfo(70)
            server.takeRequest()
            assertEquals(TopicPolicy.AllowEmpty, info.topics)
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.withAccess(ChannelAccess.Private).copy(topics = TopicPolicy.RequireName))
            val edit = server.takeRequest()
            assertEquals("PATCH", edit.method)
            assertEquals("/api/v1/streams/70", edit.url.encodedPath)
            assertEquals("is_private=true&history_public_to_subscribers=false&topics_policy=disable_empty_topic", edit.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.editChannel(info, info.withAccess(ChannelAccess.Private).copy(sharedHistory = true))
            assertEquals("is_private=true&history_public_to_subscribers=true", server.takeRequest().body!!.utf8())
            server.reply("""{"result":"success","ignored_parameters_unsupported":["topics_policy"]}""")
            assertTrue(runCatching { client.editChannel(info, info.copy(topics = TopicPolicy.GeneralOnly)) }.isFailure)
            server.takeRequest()
            server.reply("""{"result":"success"}""")
            client.archive(70, true)
            assertEquals("DELETE", server.takeRequest().method)
            server.reply(fixture("streams"))
            assertEquals(90L, client.archivedChannels().single().channel.id)
            assertEquals("false", server.takeRequest().url.queryParameter("exclude_archived"))
            server.reply("""{"result":"success"}""")
            client.archive(90, false)
            val restore = server.takeRequest()
            assertEquals("PATCH", restore.method)
            assertEquals("/api/v1/streams/90", restore.url.encodedPath)
            assertEquals("is_archived=false", restore.body!!.utf8())
        }
    }

    @Test fun `channel email gates sender id and rejects ignored parameters malformed replies and unavailable gateways`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 225)
            val before = server.requestCount
            assertEquals(Problem.Forbidden, (runCatching { client.channelEmail(70) }.exceptionOrNull() as? ChatFailure)?.problem)
            assertEquals(before, server.requestCount)
            server.registerLevel(client, 226)
            server.reply(fixture("channel-email"))
            assertEquals("research.demo@example.org", client.channelEmail(70)!!.format(ChannelEmailOptions(showSender = false)))
            val gateway = server.takeRequest()
            assertEquals("GET", gateway.method)
            assertEquals("/api/v1/streams/70/email_address", gateway.url.encodedPath)
            assertNull(gateway.url.query)
            server.registerLevel(client, 334)
            val legacy = server.requestCount
            assertEquals(Problem.Forbidden, (runCatching { client.channelEmail(70, 1) }.exceptionOrNull() as? ChatFailure)?.problem)
            assertEquals(legacy, server.requestCount)
            server.registerLevel(client, 335)
            server.reply(fixture("channel-email-sender"))
            val address = client.channelEmail(70, 7)!!
            assertEquals("inbox+research.demo7.show-sender.include-footer@example.invalid",
                address.format(ChannelEmailOptions(includeFooter = true)))
            val selected = server.takeRequest()
            assertEquals("GET", selected.method)
            assertEquals("/api/v1/streams/70/email_address", selected.url.encodedPath)
            assertEquals("sender_id=7", selected.url.query)
            server.reply("""{"result":"success","email":""}""")
            assertNull(client.channelEmail(70))
            server.takeRequest()
            for (reply in listOf("""{"result":"success","email":"demo@example.invalid","ignored_parameters_unsupported":["sender_id"]}""",
                    """{"result":"error","email":"demo@example.invalid"}""", """{"result":"success","email":false}""",
                    """{"result":"success","email":"bad address"}""")) {
                server.reply(reply)
                assertEquals(Problem.Server, (runCatching { client.channelEmail(70, 1) }.exceptionOrNull() as? ChatFailure)?.problem)
                assertEquals("sender_id=1", server.takeRequest().url.query)
            }
        }
    }

    @Test fun `demo channel email distinguishes senders and blocks unowned bots read only and archived channels`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val addresses = listOf(null, client.me.id, 7L).map { client.channelEmail(20, it).format(ChannelEmailOptions()) }
        assertEquals(3, addresses.distinct().size)
        assertTrue(addresses.all { it.endsWith(".show-sender@example.invalid") })
        assertTrue(runCatching { client.channelEmail(20, 2) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { client.channelEmail(20, 9) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { client.channelEmail(40) }.exceptionOrNull() is ChatFailure)
        client.archive(20, true)
        assertTrue(runCatching { client.channelEmail(20) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `subscriptions preserve modern mixed posting grants and the demo enforces replies only`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("subscriptions"))
            val rows = client.subscriptions().associateBy { it.channel.id }
            assertEquals(PostingRules(post = GroupPermission(emptySet(), setOf(11))), rows.getValue(40).posting)
            assertEquals(PostingRules(GroupPermission(setOf(2), setOf(12)), GroupPermission(emptySet(), setOf(11))), rows.getValue(50).posting)
        }
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val existing = Conversation.Thread(client.channelInfo(50).channel, "Coffee spots")
        val readOnly = Conversation.Thread(client.channelInfo(40).channel, "Android beta")
        for (chat in listOf(readOnly, existing.copy(topic = "New"))) {
            assertTrue(runCatching { client.send(chat, "blocked") }.exceptionOrNull() is ChatFailure)
            val item = Delivery(DeliveryTarget.Message(chat), "blocked", 3165826990)
            assertTrue(runCatching { client.schedule(item) }.exceptionOrNull() is ChatFailure)
        }
        assertEquals("reply", client.source(client.send(existing, "reply")))
    }

    @Test fun `archiving preserves history and subscription but blocks scheduled sends until restored`() = runBlocking {
        var clock = 1767079000L
        val client = DemoClient({ fixture(it.removeSuffix(".json")) }) { clock }
        val info = client.channelInfo(20)
        val channel = info.channel.copy(name = "Product")
        client.editChannel(info, info.copy(channel = channel))
        val thread = Conversation.Thread(channel, "Inbox layout")
        val feed = Feed.Chat(thread)
        assertEquals(thread, client.messages(feed).messages.first().conversation)
        val draft = Delivery(DeliveryTarget.Message(thread), "Delayed", clock + 60)
        val id = client.schedule(draft).id
        client.archive(channel.id, true)
        clock += 90
        assertEquals(4, client.messages(feed).messages.size)
        assertTrue(client.pending(ScheduleKind.Messages).single().failed)
        assertFalse(channel in client.channels())
        assertTrue(runCatching { client.deleteTopic(thread) }.isFailure)
        client.archive(channel.id, false)
        assertTrue(channel in client.channels())
        client.schedule(draft.copy(id = id, at = clock + 60))
        clock += 60
        assertEquals(5, client.messages(feed).messages.size)
    }

    @Test fun `refuses redirects instead of forwarding authorization`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/other").build())
            server.reply(fixture("profile"))
            val failure = runCatching { Zulip().connect(account, server.url("/").toString().dropLast(1)) }.exceptionOrNull()
            assertTrue(failure is ChatFailure)
            assertEquals(1, server.requestCount)
        }
    }

    @Test fun `registered message size applies to sends edits and scheduled writes before transport`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue").replace("\"max_message_length\":10000", "\"max_message_length\":2"))
            server.reply("{}")
            val registered = client.changes().take(1).toList().single()
            assertEquals(2, registered.filterIsInstance<Change.Preferences>().single().messageLimit)
            repeat(2) { server.takeRequest() }
            val chat = Conversation.Thread(Channel(20, "design"), "Layout")
            val count = server.requestCount
            server.reply("""{"id":114}""")
            val text = "🚀🌸!"
            assertTrue(runCatching { client.send(chat, text) }.exceptionOrNull() is ChatFailure)
            assertTrue(runCatching { client.change(109, MessageChange.Edit("old", text)) }.exceptionOrNull() is ChatFailure)
            val item = Delivery(DeliveryTarget.Message(chat), text, 3165826990L)
            for (delivery in listOf(item, item.copy(id = 3))) {
                assertTrue(runCatching { client.schedule(delivery) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(count, server.requestCount)
            assertEquals(114L, client.send(chat, "🚀🌸"))
            assertEquals("/api/v1/messages", server.takeRequest().url.encodedPath)
        }
    }

    @Test fun `does not replay a message on an immediate retry response`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val chat = Conversation.Thread(Channel(20, "design"), "Layout")
            server.enqueue(MockResponse.Builder().code(503).addHeader("Retry-After", "0").build())
            server.reply("""{"id":114}""")
            val result = runCatching { client.send(chat, "hello") }
            assertEquals(2, server.requestCount) // profile + exactly one send
            assertTrue(result.exceptionOrNull() is ChatFailure)
        }
    }

    @Test fun `manual retry keeps the original queue and local ID even after queue release`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val echo = client as EchoClient
            val chat = Conversation.Thread(Channel(20, "design"), "Layout")
            server.reply(fixture("queue"))
            server.reply("""{"id":114}""")
            server.reply("{}")
            server.reply("""{"id":114}""")
            var attempt: SendAttempt? = null
            client.changes().first {
                val captured = SendAttempt(java.util.UUID.randomUUID(), chat.topic, queue = echo.echoQueue)
                attempt = captured
                assertEquals(114L, echo.send(chat, "hello", captured))
                true
            }
            assertNull(echo.echoQueue)
            val original = requireNotNull(attempt)
            assertEquals(114L, echo.send(chat, "hello", original.copy(uncertain = true)))
            server.takeRequest()
            val sent = server.takeRequest()
            val body = sent.body!!.utf8()
            assertTrue("queue_id=demo-queue" in body && "local_id=${original.id}" in body)
            assertEquals("DELETE", server.takeRequest().method)
            val retry = server.takeRequest()
            assertEquals(body, retry.body!!.utf8())
            assertEquals(original.id.toString(), retry.headers["Idempotency-Key"])
        }
    }

    @Test fun `send transmits the requested UUID and distinguishes rejection from an in flight retry`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val chat = Conversation.Thread(Channel(20, "design"), "Layout")
            val requestId = java.util.UUID.randomUUID()
            suspend fun attempt() = runCatching { client.send(chat, "hello", requestId) }.exceptionOrNull() as ChatFailure
            server.enqueue(MockResponse.Builder().code(409).body(fixture("send-pending")).build())
            assertEquals(Problem.SendPending, attempt().problem)
            server.enqueue(MockResponse.Builder().code(400).body(fixture("send-rejected")).build())
            assertEquals(Problem.BroadcastDenied, attempt().problem)
            repeat(2) { assertEquals(requestId.toString(), server.takeRequest().headers["Idempotency-Key"]) }
            for ((code, problem) in listOf(400 to Problem.Rejected, 401 to Problem.Credentials, 403 to Problem.Forbidden,
                409 to Problem.Rejected, 429 to Problem.RateLimit, 502 to Problem.Server)) {
                server.enqueue(MockResponse.Builder().code(code).body("{}").build())
                assertEquals(problem, attempt().problem)
            }
            server.reply("""{"id":0}""")
            assertEquals(Problem.Server, attempt().problem)
        }
    }

    @Test fun `rendered messages flags and reactions arrive in order or require a full snapshot`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.reply(fixture("message-updates"))
            server.reply("""{"events":[{"id":5,"type":"reaction","op":"add"},{"id":6,"type":"delete_message","message_id":114}]}""")
            server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(3).toList() }
            val updates = changes[1].filterIsInstance<Change.MessageUpdates>().single().items
            val incoming = updates.first() as MessageUpdate.New
            assertEquals("local-1", incoming.localId)
            assertFalse(incoming.message.unread)
            assertEquals(114L, incoming.message.id)
            assertEquals("/user_avatars/1/alex.png?v=3", incoming.message.senderAvatar(client.organization))
            assertEquals("smile", (updates[1] as MessageUpdate.React).reaction.emoji.name)
            assertEquals(MessageUpdate.Flags(setOf(114), MessageUpdate.Flag.Starred, true), updates[2])
            assertEquals(MessageUpdate.Flags(setOf(114), MessageUpdate.Flag.Read, false), updates[3])
            assertTrue(Change.History in changes[2])
            assertTrue(changes[2].none { it is Change.MessageUpdates })
        }
    }

    @Test fun `only an explicit empty subject can add a general chat topic from an event`() {
        val source = fixture("message-updates")
        fun incoming(data: String): MessageUpdate.New? {
            val events = json.decodeFromString<Map<String, List<kotlinx.serialization.json.JsonObject>>>(data).getValue("events")
            return events.messageUpdates(Person(1, "Alex"))?.items?.first() as? MessageUpdate.New
        }
        assertNull(incoming(source.replace("\"subject\"", "\"missing\"")))
        assertNull(incoming(source.replace("\"stream_id\":20", "\"stream_id\":0")))
        val general = requireNotNull(incoming(source.replace("Inbox layout", "")))
        assertEquals(Conversation.Thread(Channel(20, "design"), ""), general.message.conversation)
    }

    @Test fun `edits previews unsorted moves and both deletion shapes arrive in queue order`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.reply(fixture("message-revisions"))
            server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList().last() }
            val updates = changes.filterIsInstance<Change.MessageUpdates>().single().items
            val edit = updates[0] as MessageUpdate.Edit
            assertEquals("<p><strong>reviews</strong></p>", edit.html)
            assertTrue(edit.action == true && edit.flags.starred && edit.flags.mentioned && edit.flags.alerted)
            assertFalse(edit.flags.unread || edit.renderingOnly)
            val preview = updates[1] as MessageUpdate.Edit
            assertTrue(preview.renderingOnly)
            assertNull(preview.action)
            val moved = updates[2] as MessageUpdate.Edit
            val move = requireNotNull(moved.move)
            assertEquals(setOf(114L, 117L), move.ids)
            assertEquals(21L, move.toChannel)
            assertEquals("#27", move.urls!!.single().label)
            assertTrue(moved.flags.wildcardMentioned)
            assertEquals("Review #27", (updates[3] as MessageUpdate.Edit).move!!.topic)
            assertEquals("", (updates[4] as MessageUpdate.Edit).move!!.topic)
            assertEquals(MessageUpdate.Delete(setOf(118L)), updates[5])
            assertEquals(MessageUpdate.Delete(setOf(114L, 119L)), updates[6])
            assertEquals(MoveRange.FromHere, changes.filterIsInstance<Change.TopicMoves>().single().moves.single().range)
        }
    }

    @Test fun `partial revisions invalidate the whole batch and legacy preview updates keep action status`() {
        val source = fixture("message-revisions")
        fun decode(data: String) = json.decodeFromString<Map<String, List<kotlinx.serialization.json.JsonObject>>>(data).getValue("events")
        val me = Person(1, "Alex")
        for (invalid in listOf(source.replace("[117,114]", "[117]"), source.replace("[114,119]", "[0,119]"),
            source.replace("\"orig_subject\"", "\"missing\""), source.replace("\"rendered_content\"", "\"missing\""),
            source.replace("\"flags\"", "\"missing\""), source.replace("\"new_stream_id\":21", "\"new_stream_id\":null")))
            assertNull(decode(invalid).messageUpdates(me))
        val events = decode(source.replace("\"user_id\":null,", "").replace("\"rendering_only\":true,", ""))
        val preview = events.messageUpdates(me)!!.items[1] as MessageUpdate.Edit
        assertTrue(preview.renderingOnly)
        val stars = mutableSetOf<Long>()
        assertEquals(Change.StarCount(1), stars.updateStars(events.take(2)))
        assertEquals(Change.StarCount(0), stars.updateStars(events.drop(2)))
    }

    @Test fun `an incomplete edit in the delivery batch requires reloading but still confirms the local send`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.reply(fixture("message-updates").replace("\"type\":\"reaction\"", "\"type\":\"update_message\""))
            server.reply("{}")
            val batch = withTimeout(5_000) { client.changes().take(2).toList().last() }
            assertTrue(batch.none { it is Change.MessageUpdates })
            assertEquals("local-1", batch.filterIsInstance<Change.Delivered>().single().receipt.localId)
        }
    }

    @Test fun `event queue acknowledges heartbeats, ignores replays and closes on cancellation`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.reply(fixture("events"))
            server.reply("""{"events":[{"id":3,"type":"reaction"},{"id":5,"type":"heartbeat"}]}""")
            server.reply("""{"events":[{"id":6,"type":"stream"}]}""")
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(3).toList() }
            val updates = Change.MessageUpdates(listOf(MessageUpdate.React(113, Reaction(Emoji("tada", "1f389"), 2), true),
                MessageUpdate.Flags(setOf(111, 113), MessageUpdate.Flag.Read, true)))
            assertEquals(listOf(setOf(Change.Registered), setOf(Change.History, updates), setOf(Change.Channels)), changes)
            val registration = server.takeRequest()
            assertEquals("/api/v1/register", registration.url.encodedPath)
            assertEquals("POST", registration.method)
            for (cursor in listOf("-1", "4", "5")) {
                val url = server.takeRequest().url
                assertEquals("/api/v1/events", url.encodedPath)
                assertEquals("demo-queue", url.queryParameter("queue_id"))
                assertEquals(cursor, url.queryParameter("last_event_id"))
            }
            val cleanup = server.takeRequest()
            assertEquals("DELETE", cleanup.method)
            assertEquals("queue_id=demo-queue", cleanup.body!!.utf8())
        }
    }

    @Test fun `typing uses the right recipients and the last event per person and target`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("typing-queue"))
            server.reply(fixture("typing-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val config = batches.first().filterIsInstance<Change.PrivacySettings>().single()
            assertEquals(TypingTiming(8000, 4000, 12000, true), config.timing)
            assertEquals(false, config.settings[Privacy.ChannelTyping])
            assertEquals(true, config.settings[Privacy.DirectTyping])
            val inbox = topicKey(20, "Inbox layout")
            assertEquals(setOf(Change.PrivacySettings(mapOf(Privacy.DirectTyping to false)),
                Change.Typing(mapOf(Typist(inbox, 2) to false, Typist("dm:4,5", 4) to true,
                    Typist(inbox, 6, 111) to true, Typist("dm:3", 3, 112) to true))), batches.last())
            val registration = server.takeRequest().body!!.utf8()
            assertTrue("stream_typing_notifications" in registration && "typing_edit_message" in registration)
            repeat(2) { server.takeRequest() }
            repeat(4) { server.reply("""{"result":"success"}""") }
            val dm = Conversation.Direct.of(listOf(Person(5, "Nora"), client.me, Person(4, "Sam")), client.me)
            client.typing(TypingTarget(dm), true)
            val start = server.takeRequest()
            assertEquals("/api/v1/typing", start.url.encodedPath)
            assertEquals("type=direct&to=%5B4%2C5%5D&op=start", start.body!!.utf8())
            client.typing(TypingTarget(Conversation.Thread(Channel(20,"design"), "")), false)
            assertEquals("type=channel&stream_id=20&topic=&op=stop", server.takeRequest().body!!.utf8())
            client.typing(TypingTarget(dm, 105), true)
            val edit = server.takeRequest()
            assertEquals("/api/v1/messages/105/typing", edit.url.encodedPath)
            assertEquals("op=start", edit.body!!.utf8())
            client.setPrivacy(Privacy.DirectTyping, false)
            val request = server.takeRequest()
            assertEquals("PATCH", request.method)
            assertEquals("/api/v1/settings", request.url.encodedPath)
            assertEquals("send_private_typing_notifications=false", request.body!!.utf8())
        }
    }

    @Test fun `alert words use complete snapshots including clears and send a phrase as one JSON string`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("alert-queue"))
            server.reply(fixture("alert-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val words = listOf("dark mode", "build cache")
            assertEquals(setOf(Change.Registered, Change.Alerts(words)), batches.first())
            assertEquals(setOf(Change.Alerts(emptyList())), batches.last())
            assertEquals(2, Regex("alert_words").findAll(server.takeRequest().body!!.utf8()).count())
            repeat(2) { server.takeRequest() }
            server.reply(fixture("alert-words"))
            assertEquals(words, client.alertWords())
            assertEquals("/api/v1/users/me/alert_words", server.takeRequest().url.encodedPath)
            for (method in listOf("POST", "DELETE")) {
                server.reply(fixture("alert-words"))
                assertEquals(words, client.changeAlertWord("A & B", method == "POST"))
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("""alert_words=["A & B"]""", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            server.reply(fixture("messages"))
            assertEquals(113L, client.messages(Feed.Recent).messages.single { it.alerted }.id)
        }
    }

    @Test fun `automated notices distinguish missing invalid and disabled settings at each feature level`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(level: Int, data: String = queue): AutomatedNotices? {
                server.reply(data.replace("525", level.toString())); server.reply("{}")
                val value = client.organizationDefaults().notices
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            val first = mapOf(Announcement.Channels to 10L, Announcement.Users to 10L)
            val all = first + (Announcement.Updates to null)
            assertNull(load(240))
            assertEquals(AutomatedNotices(first, null), load(241))
            assertEquals(AutomatedNotices(all, null), load(242))
            assertEquals(AutomatedNotices(all, null), load(433))
            assertEquals(AutomatedNotices(all, true), load(434))
            for (bad in listOf("-2", "0", "\"85\"", "true", "null", "{}")) {
                val malformed = queue.replace("announcements_stream_id\":10", "announcements_stream_id\":$bad")
                    .replace("channel_events_messages\":true", "channel_events_messages\":\"true\"")
                assertEquals(AutomatedNotices(mapOf(Announcement.Updates to null), null), load(525, malformed))
            }
        }
    }

    @Test fun `notice destinations include unjoined channels and preserve web access and sparse writes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val web = NoticeChannel(Channel(80, "changelog"), true)
            val team = NoticeChannel(Channel(85, "moderators", true))
            for (level in listOf(241, 315, 356)) {
                server.reply(fixture("notice-channels"))
                assertEquals(listOf(NoticeChannel(Channel(10, "general")), web, team), client.noticeChannels(level))
                val request = server.takeRequest()
                assertEquals("/api/v1/streams", request.url.encodedPath)
                assertEquals("true", request.url.queryParameter(if (level >= 356) "include_all" else "include_all_active"))
                assertEquals(if (level >= 315) "true" else null, request.url.queryParameter("exclude_archived"))
            }
            assertTrue(runCatching { client.setChannelEvents(false, 433) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.setAnnouncement(Announcement.Updates, team, 241) }.exceptionOrNull() is IllegalArgumentException)
            suspend fun check(field: String, send: suspend () -> Unit) {
                server.reply("""{"result":"success"}""")
                send()
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals(field, request.body!!.utf8())
            }
            check("new_stream_announcements_stream_id=-1") { client.setAnnouncement(Announcement.Channels, null, 241) }
            check("signup_announcements_stream_id=85") { client.setAnnouncement(Announcement.Users, team, 241) }
            check("zulip_update_announcements_stream_id=80") { client.setAnnouncement(Announcement.Updates, web, 242) }
            check("send_channel_events_messages=false") { client.setChannelEvents(false, 434) }
        }
    }

    @Test fun `notice events update creation availability and refresh administration independently`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-creation-queue").replace("417", "525"))
            server.reply(fixture("notice-events"))
            server.reply("""{"events":[{"id":3,"type":"realm","op":"update_dict","data":{"new_stream_announcements_stream_id":80}}]}""")
            server.reply("""{"events":[{"id":4,"type":"realm","op":"update","property":"send_channel_events_messages","value":true}]}""")
            server.reply("{}")
            val batches = withTimeout(5_000) { client.changes().take(4).toList() }
            assertEquals(listOf(10L, null, 80L), batches.take(3).map { it.filterIsInstance<Change.ChannelCreation>().single().policy.announcementChannel })
            assertTrue(batches.drop(1).all { Change.AutomatedNoticesChanged in it })
            assertTrue(batches.last().none { it is Change.ChannelCreation })
        }
    }

    @Test fun `demo notices preserve channel membership and disable archived destinations`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val initial = demo.organizationDefaults()
        val joined = demo.channels()
        val team = demo.noticeChannels(initial.level).single { it.channel.id == 85L }
        assertFalse(team.channel in joined)
        demo.setAnnouncement(Announcement.Users, team, initial.level)
        demo.setAnnouncement(Announcement.Channels, null, initial.level)
        demo.setChannelEvents(false, initial.level)
        assertEquals(joined, demo.channels())
        assertNull(demo.changes().first().filterIsInstance<Change.ChannelCreation>().single().policy.announcementChannel)
        val next = demo.organizationDefaults().notices!!
        assertEquals(false, next.events); assertEquals(85L, next.destinations[Announcement.Users])
        demo.archive(team.channel.id, true)
        assertNull(demo.organizationDefaults().notices!!.destinations[Announcement.Users])
        assertTrue(runCatching { demo.setAnnouncement(Announcement.Users, team, initial.level) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `moderation distinguishes unsupported settings from disabled reporting and writes one channel ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val queue = fixture("organization-privacy-queue")
            suspend fun load(snapshot: String): Moderation? {
                server.reply(snapshot); server.reply("{}")
                val value = client.organizationDefaults().moderation
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
                return value
            }
            val field = "realm_moderation_request_channel_id"
            assertNull(load(queue.replace("525", "330")))
            assertNull(load(queue.replace(field, "other")))
            for (invalid in listOf("0", "-2", "\"85\"", "true", "null", "{}"))
                assertNull(load(queue.replace("\"$field\":85", "\"$field\":$invalid")))
            assertEquals(Moderation(85L), load(queue.replace("525", "331")))
            assertEquals(Moderation(null), load(queue.replace("\"$field\":85", "\"$field\":-1")))
            val team = Channel(85, "moderators", true)
            assertTrue(runCatching { client.setModerationChannel(team.copy(private = false), 331) }.exceptionOrNull() is IllegalArgumentException)
            assertTrue(runCatching { client.setModerationChannel(null, 330) }.exceptionOrNull() is IllegalArgumentException)
            for (next in listOf(team, null)) {
                server.reply("""{"result":"success"}""")
                client.setModerationChannel(next, 331)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/realm", request.url.encodedPath)
                assertEquals("moderation_request_channel_id=${next?.id ?: -1}", request.body!!.utf8())
            }
        }
    }

    @Test fun `moderation requests all accessible channel metadata and excludes archived and public destinations`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val channels = fixture("moderation-channels").replace("\"streams\":[", """"streams":[
                {"stream_id":10,"name":"open","invite_only":false},
                {"stream_id":11,"name":"web","invite_only":true,"is_web_public":true},
                {"stream_id":12,"name":"old","invite_only":true,"is_archived":true},""")
            for ((level, field) in mapOf(355 to "include_all_active", 356 to "include_all")) {
                server.reply(channels)
                assertEquals(listOf(Channel(85, "moderators", true)), client.moderationChannels(level))
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/v1/streams", request.url.encodedPath)
                assertEquals(setOf(field, "exclude_archived"), request.url.queryParameterNames)
                assertEquals("true", request.url.queryParameter(field))
                assertEquals("true", request.url.queryParameter("exclude_archived"))
            }
        }
    }

    @Test fun `demo moderation routes reports without joining private channels and stops on disable or archive`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val initial = demo.organizationDefaults()
        val joined = demo.channels()
        suspend fun reports() = demo.changes().first().filterIsInstance<Change.Moderation>().single().types
        val options = demo.moderationChannels(initial.level)
        val team = options.single { it.id == initial.moderation!!.channelId }
        assertFalse(team in joined)
        assertTrue("spam" in reports())
        demo.setModerationChannel(null, initial.level)
        assertTrue(reports().isEmpty())
        assertTrue(runCatching { demo.report(111, "spam", "") }.exceptionOrNull() is ChatFailure)
        val other = options.single { it.id != team.id }
        demo.setModerationChannel(other, initial.level)
        demo.report(111, "spam", "")
        assertEquals(joined, demo.channels())
        assertEquals(initial.copy(moderation = Moderation(other.id)), demo.organizationDefaults())
        demo.archive(other.id, true)
        assertTrue(reports().isEmpty())
        assertTrue(runCatching { demo.setModerationChannel(other, initial.level) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `a live channel selection restores reporting after a disabled registration`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("report-queue").replace("\"realm_moderation_request_channel_id\":99", "\"realm_moderation_request_channel_id\":-1"))
            server.reply(fixture("moderation-enabled"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            assertTrue(Change.Moderation(emptyMap()) in batches.first())
            assertEquals("Spam", batches.last().filterIsInstance<Change.Moderation>().single().types["spam"])
        }
    }

    @Test fun `reporting tracks the moderation channel and sends the selected reason and optional context`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("report-queue"))
            server.reply(fixture("moderation-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val types = batches.first().filterIsInstance<Change.Moderation>().single().types
            assertEquals("Community guidelines", types["norms"])
            assertEquals(setOf(Change.Moderation(emptyMap())), batches.last())
            repeat(3) { server.takeRequest() }
            server.reply("""{"result":"success"}""")
            client.report(109, "other", "A & B")
            val request = server.takeRequest()
            assertEquals("POST", request.method)
            assertEquals("/api/v1/messages/109/report", request.url.encodedPath)
            assertEquals("report_type=other&description=A & B", java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success"}""")
            client.report(110, "spam", "")
            assertEquals("report_type=spam", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `account mute events replace the entire set and requests identify users by ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("muted-queue"))
            server.reply(fixture("muted-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(setOf(Change.Registered, Change.MutedUsers(setOf(2))), batches.first())
            assertEquals(setOf(Change.MutedUsers(setOf(3))), batches.last())
            val form = server.takeRequest().body!!.utf8()
            assertEquals(2, Regex("muted_users").findAll(form).count())
            repeat(2) { server.takeRequest() }
            for (method in listOf("POST", "DELETE")) {
                server.reply("""{"result":"success"}""")
                client.muteUser(2, method == "POST")
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/users/me/muted_users/2", request.url.encodedPath)
            }
        }
    }

    @Test fun `administrators fetch another user's status and send only changed text and emoji fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val success = """{"result":"success"}"""
            server.reply(fixture("availability-queue"))
            server.reply(success)
            withTimeout(5_000) { client.changes().take(1).toList() }
            repeat(2) { server.takeRequest() }
            server.reply(fixture("user-status"))
            val original = client.userStatus(2)
            assertEquals(UserStatus("Planning", Emoji("northstar", "21", "realm_emoji")), original)
            val get = server.takeRequest()
            assertEquals("GET", get.method)
            assertEquals("/api/v1/users/2/status", get.url.encodedPath)
            suspend fun change(before: UserStatus, after: UserStatus, expected: String) {
                server.reply(success)
                client.updateUser(2, UserMutation.Status(before, after))
                val request = server.takeRequest()
                assertEquals("POST", request.method)
                assertEquals(get.url, request.url)
                assertEquals(expected, request.body!!.utf8())
            }
            change(original, original.copy(text = "Design"), "status_text=Design")
            change(original, original.copy(emoji = null), "emoji_name=")
            change(original, UserStatus(), "status_text=&emoji_name=")
            change(UserStatus(), original, "status_text=Planning&emoji_name=northstar&emoji_code=21&reaction_type=realm_emoji")
            server.reply("""{"result":"success","status":{}}""")
            assertEquals(UserStatus(), client.userStatus(2))
        }
    }

    @Test fun `sparse status events retain the other field across batches and ignore away-only changes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("availability-queue"))
            server.reply(fixture("status-events"))
            server.reply("""{"events":[{"id":5,"type":"user_status","user_id":2,"emoji_name":""},{"id":6,"type":"user_status","user_id":3,"status_text":""}]}""")
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(3).toList() }
            val labels = batches.map { it.filterIsInstance<Change.Statuses>().single().items.mapValues { item -> item.value.label } }
            assertEquals(mapOf(2L to "🎨 Design review"), labels[0])
            assertEquals(mapOf(2L to "🎨 Planning", 3L to "🚗 Away"), labels[1])
            assertEquals(mapOf(2L to "Planning", 3L to "🚗"), labels[2])
        }
    }

    @Test fun `modern presence reuses the registration cursor and status clearing removes the emoji`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("availability-queue"))
            server.reply(fixture("availability-events"))
            server.reply("""{"result":"success"}""")
            val batches = withTimeout(5_000) { client.changes().take(2).toList() }
            val config = batches.first().filterIsInstance<Change.PresenceStart>().single().config
            assertEquals(70L, config.interval)
            assertEquals(160L, config.threshold)
            assertEquals(42L, config.page.cursor)
            assertEquals("🎨 Design review", batches.first().filterIsInstance<Change.Statuses>().single().items.getValue(2).label)
            assertEquals(setOf(Change.Statuses(mapOf(2L to UserStatus())), Change.Online(mapOf(
                3L to LastSeen(1767078901, 1767078901), 5L to LastSeen(idle = 1767078901)))), batches.last())
            val registration = server.takeRequest().body!!.utf8()
            assertTrue("slim_presence=true" in registration && "simplified_presence_events" in registration)
            repeat(2) { server.takeRequest() }
            server.reply(fixture("presence"))
            val page = client.presence(config.page.cursor, true)
            assertEquals(45L, page.cursor)
            assertEquals(1767078960L, page.users.getValue(3).active)
            val request = server.takeRequest()
            assertEquals("/api/v1/users/me/presence", request.url.encodedPath)
            assertEquals("status=active&last_update_id=42&new_user_input=true", request.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.setStatus(UserStatus())
            val clear = server.takeRequest()
            assertEquals("/api/v1/users/me/status", clear.url.encodedPath)
            assertEquals("status_text=&emoji_name=&emoji_code=&reaction_type=", clear.body!!.utf8())
        }
    }

    @Test fun `group autocomplete respects named and anonymous permission groups and demo previews resolve IDs`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("user-groups"))
            val groups = client.groups()
            val directory = GroupDirectory(groups.associateBy { it.id }, emptyList())
            val query = Selection("@", 1).mentionQuery()!!
            assertEquals(listOf("Design team", "Mobile"), query.matches(directory, 1, emptySet(), true).map { it.name })
            assertEquals("Mobile", query.matches(directory, 3, emptySet(), true).single().name)
            assertTrue(query.matches(directory, 6, emptySet(), true).isEmpty())
            val body = MessageBody(localMarkdown("@_**Maya Chen|2** @*Design team* `@**topic**`", groups))
            assertEquals("Maya Chen @Design team @**topic**", body.preview)
            val spans = (body.blocks.single() as Block.Paragraph).spans
            assertEquals(2L, spans.first().mention)
            assertEquals(11L, spans.single { it.group != null }.group)
        }
    }

    @Test fun `channel permissions follow registration levels and live delete policy grants`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val rules = fixture("group-rules")
            suspend fun register(level: Int): List<Change.GroupSettings> {
                server.reply("""{"queue_id":"g","last_event_id":-1,"zulip_feature_level":$level,"server_supported_permission_settings":$rules,"realm_can_set_delete_message_policy_group":10}""")
                server.reply("""{"events":[{"id":1,"type":"realm","op":"update","property":"can_set_delete_message_policy_group","value":11}]}""")
                server.reply("""{"result":"success"}""")
                val batch = withTimeout(5000) { client.changes().take(2).toList() }
                repeat(3) { server.takeRequest() }
                return batch.map { it.filterIsInstance<Change.GroupSettings>().single() }
            }
            val old = register(332).first().channelRules
            assertEquals(setOf(ChannelRule.Remove, ChannelRule.Administer), old.keys)
            val current = register(441)
            assertEquals(listOf(10L, 11L), current.map { it.setDeletePolicy!!.groups.single() })
            assertEquals(ChannelRule.entries.toSet(), current.last().channelRules.keys)
            assertFalse(current.last().channelRules.getValue(ChannelRule.Administer).everyone)
            assertTrue(current.last().channelRules.getValue(ChannelRule.Post).everyone)
            val bad = rules.replaceFirst("\"allowed_system_groups\":[]", "\"allowed_system_groups\":[null]")
            assertFalse(ChannelRule.Post in json.parseToJsonElement(bad).let { it as kotlinx.serialization.json.JsonObject }.channelRules())
        }
    }

    @Test fun `every channel permission sends one guarded old and new pair and rejects unsupported updates`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("channel-permissions"))
            val info = client.channelInfo(20)
            server.takeRequest()
            val mixed = GroupPermission(setOf(3), setOf(11))
            val owners = GroupPermission(emptySet(), setOf(10))
            suspend fun rejected(updated: ChannelInfo) {
                try { client.editChannel(info, updated); fail() } catch (_: ChatFailure) { }
            }
            rejected(info.copy(post = mixed))
            server.reply("""{"queue_id":"q","last_event_id":-1,"zulip_feature_level":441}""")
            server.reply("""{"result":"success"}""")
            client.changes().first()
            repeat(2) { server.takeRequest() }
            rejected(info.copy(post = mixed, createTopic = owners))
            rejected(info.copy(post = mixed, description = "Unreviewed"))
            for (rule in ChannelRule.entries) {
                server.reply("""{"result":"success"}""")
                val value = if (rule == ChannelRule.CreateTopic) owners else mixed
                client.editChannel(info, info.withPermission(rule, value))
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertTrue(request.url.encodedPath.endsWith("/streams/20"))
                val body = java.net.URLDecoder.decode(request.body!!.utf8(), Charsets.UTF_8)
                assertTrue(body.startsWith("${rule.field}="))
                assertFalse(body.contains('&'))
                if (rule == ChannelRule.CreateTopic) assertEquals(
                    """can_create_topic_group={"old":{"direct_members":[2],"direct_subgroups":[12]},"new":10}""", body)
                if (rule == ChannelRule.Post) assertEquals(
                    """can_send_message_group={"old":9,"new":{"direct_members":[3],"direct_subgroups":[11]}}""", body)
            }
            server.reply("""{"result":"success","ignored_parameters_unsupported":["can_send_message_group"]}""")
            rejected(info.copy(post = mixed))
        }
    }

    @Test fun `permission editor follows registration constraints and sends old and new values only for edits`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val metadata = fixture("group-rules")
            server.reply("""{"queue_id":"g","last_event_id":-1,"zulip_feature_level":326,"server_supported_permission_settings":$metadata}""")
            server.reply("""{"result":"success"}""")
            val rules = client.changes().take(1).toList().single().filterIsInstance<Change.GroupSettings>().single().rules
            server.takeRequest()
            server.takeRequest()
            server.reply(fixture("user-groups"))
            val groups = client.groups().associateBy { it.id }
            server.takeRequest()
            val directory = GroupDirectory(groups, listOf(client.me))
            val mention = rules.getValue(GroupRule.Mention)
            val manage = rules.getValue(GroupRule.Manage)
            assertFalse(mention.accepts(groups.getValue(10)))
            assertFalse(manage.accepts(groups.getValue(9)))
            assertTrue(manage.accepts(groups.getValue(10)))
            assertFalse(manage.accepts(groups.getValue(13)))
            val everyone = mention.initial(directory, 1)!!
            val person = mention.toggle(everyone, client.me, directory)
            assertEquals(GroupPermission(setOf(1), emptySet()), person)
            val mixed = mention.toggle(person, groups.getValue(12), directory)
            assertTrue(mention.valid(mixed, directory))
            assertFalse(mention.copy(systemOnly = true).valid(mixed, directory))
            assertEquals(everyone, mention.toggle(mixed, groups.getValue(9), directory))
            val group = groups.getValue(11)
            server.reply("""{"result":"success"}""")
            client.saveGroup(GroupEdit(GroupAction.Edit, group, group.withPermission(GroupRule.Mention, mixed)))
            val body = java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), Charsets.UTF_8)
            assertEquals("""can_mention_group={"new":{"direct_members":[1],"direct_subgroups":[12]},"old":10}""", body)
            server.reply(fixture("group-created"))
            val create = UserGroup(0, "Review", "", emptySet(), emptySet()).withPermission(GroupRule.Mention, everyone)
            client.saveGroup(GroupEdit(GroupAction.Create, null, create))
            assertTrue(server.takeRequest().body!!.utf8().endsWith("&can_mention_group=9"))
        }
    }

    @Test fun `group settings reconcile realm permissions and group-specific membership rules`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("group-settings-queue"))
            server.reply(fixture("group-settings-events"))
            server.reply("""{"result":"success"}""")
            val settings = withTimeout(5_000) { client.changes().take(2).toList() }.map { it.filterIsInstance<Change.GroupSettings>().single() }
            server.reply(fixture("user-groups"))
            val directory = GroupDirectory(client.groups().associateBy { it.id }, emptyList())
            val state = GroupState(directory, emptyList(), settings = settings.first())
            assertTrue(state.can(GroupAction.Create, 6))
            assertFalse(state.copy(settings = settings.last()).can(GroupAction.Create, 6))
            assertTrue(state.copy(settings = settings.last(), path = listOf(12L)).can(GroupAction.Edit, 2))
            val design = state.copy(path = listOf(11L))
            assertTrue(design.can(GroupAction.Leave, 2))
            assertFalse(design.can(GroupAction.Leave, 6))
            assertTrue(design.can(GroupAction.Join, 3))
            assertFalse(design.can(GroupAction.Members, 3))
            assertFalse(state.copy(path = listOf(10L)).can(GroupAction.Edit, 1))
        }
    }

    @Test fun `create and edit groups with sparse membership changes and explicit deactivation`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val input = UserGroup(0, "Review", "Design", setOf(1, 2), setOf(11))
            server.reply(fixture("group-created"))
            val id = client.saveGroup(GroupEdit(GroupAction.Create, null, input))
            assertEquals(14L, id)
            val create = server.takeRequest()
            assertEquals("/api/v1/user_groups/create", create.url.encodedPath)
            assertEquals("name=Review&description=Design&members=%5B1%2C2%5D&subgroups=%5B11%5D", create.body!!.utf8())
            val group = input.copy(id = id)
            suspend fun verify(action: GroupAction, updated: UserGroup, method: String, suffix: String, fields: String) {
                server.reply("""{"result":"success"}""")
                client.saveGroup(GroupEdit(action, group.copy(inactive = action == GroupAction.Reactivate), updated))
                val request = server.takeRequest()
                assertEquals(method, request.method)
                assertEquals("/api/v1/user_groups/14$suffix", request.url.encodedPath)
                assertEquals(fields, request.body?.utf8().orEmpty())
            }
            verify(GroupAction.Edit, group.copy(description = ""), "PATCH", "", "description=")
            verify(GroupAction.Members, group.copy(members = setOf(2, 3), subgroups = setOf(12)), "POST", "/members",
                "add=%5B3%5D&delete=%5B1%5D&add_subgroups=%5B12%5D&delete_subgroups=%5B11%5D")
            verify(GroupAction.Members, group.copy(subgroups = emptySet()), "POST", "/subgroups", "delete=%5B11%5D")
            verify(GroupAction.Deactivate, group.copy(inactive = true), "POST", "/deactivate", "")
            verify(GroupAction.Reactivate, group, "PATCH", "", "deactivated=false")
        }
    }

    @Test fun `group mentions resolve to nested groups and membership events invalidate the directory`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("user-groups"))
            val groups = client.groups().associateBy { it.id }
            val request = server.takeRequest()
            assertEquals("/api/v1/user_groups", request.url.encodedPath)
            assertEquals("true", request.url.queryParameter("include_deactivated_groups"))
            assertTrue(groups.getValue(10).system)
            assertTrue(groups.getValue(13).inactive)
            val body = json.decodeFromString<Messages>(fixture("messages")).page(client.me).messages.single { it.id == 106L }.body
            val id = (body.blocks.single() as Block.Paragraph).spans.last().group!!
            assertEquals(setOf(11L), groups.getValue(id).subgroups)
            server.reply(fixture("queue"))
            server.reply(fixture("group-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(setOf(Change.Groups), changes.last())
            assertTrue("user_group" in server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `registration and ordered reminder batches expose metadata without quoted bodies`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("reminder-queue"))
            server.reply(fixture("reminder-events"))
            server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            val fetch = server.takeRequest().body!!.utf8().substringAfter("fetch_event_types=").substringBefore('&')
            assertTrue("reminders" in fetch)
            assertTrue(Change.Reminders(mapOf(42L to ReminderMark(42, 109, 3165826990))) in changes.first())
            assertEquals(setOf(Change.Pending(ScheduleKind.Reminders), Change.Reminders(mapOf(
                42L to null, 43L to ReminderMark(43, 109, 3165826100), 44L to null))), changes.last())
        }
    }

    @Test fun `collection events invalidate only the corresponding lists`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.reply(fixture("collection-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(setOf(Change.Saved(CollectionKind.Drafts), Change.Saved(CollectionKind.Snippets),
                Change.Pending(ScheduleKind.Messages), Change.Pending(ScheduleKind.Reminders), Change.Uploads), changes.last())
            val body = server.takeRequest().body!!.utf8()
            for (event in listOf("drafts", "saved_snippets", "scheduled_messages", "reminders", "attachment")) assertTrue(event in body)
        }
    }

    @Test fun `revoked queue credentials invalidate offline access instead of treating it as a transient outage`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.enqueue(MockResponse.Builder().code(401).body("{}").build())
            assertEquals(listOf(setOf(Change.Disconnected, Change.AccessDenied)), withTimeout(5_000) { client.changes().toList() })
        }
    }

    @Test fun `an expired queue is replaced rather than polled again`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("queue"))
            server.enqueue(MockResponse.Builder().code(400).body(fixture("expired-queue")).build())
            server.reply(fixture("queue").replace("demo-queue", "replacement"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(6_000) { client.changes().take(3).toList() }
            assertEquals(listOf(setOf(Change.Registered), setOf(Change.Disconnected), setOf(Change.Registered)), changes)
            assertEquals(listOf("POST", "GET", "POST"), List(3) { server.takeRequest().method })
            assertEquals("queue_id=replacement", server.takeRequest().body!!.utf8())
        }
    }

    @Test fun `the last page can report a plan boundary without returning any messages`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("history-limited"))
            val page = client.messages(Feed.Recent, Position.Before(101))
            assertTrue(page.historyLimited && page.oldest && page.messages.isEmpty())
            server.reply(fixture("messages"))
            assertFalse(client.messages(Feed.Recent).historyLimited)
        }
    }

    @Test fun `broadcast reviews can count active subscribers without downloading a directory`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("broadcast-subscribers"))
            assertEquals(16, client.subscriberIds(20).size)
            assertEquals("/api/v1/streams/20/members", server.takeRequest().url.encodedPath)
            assertEquals(2, server.requestCount)
            server.reply(fixture("broadcast-rendered"))
            assertTrue(client.render("@**all** Demo update").contains("channel-wildcard-mention"))
            assertEquals("/api/v1/messages/render", server.takeRequest().url.encodedPath)
        }
    }

    @Test fun `DM grants arrive at registration and change independently of guest membership snapshots`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("direct-policy-queue"))
            server.reply(fixture("direct-policy-events"))
            server.reply("{}")
            val (initial, updated) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.MessageRules>().single().policy.direct }
            fun group(id: Long) = GroupPermission(emptySet(), setOf(id))
            assertEquals(DirectRules(GroupPermission(setOf(2), setOf(12)), group(8)), initial)
            assertEquals(DirectRules(group(9), GroupPermission(setOf(1), emptySet())), updated)
            repeat(3) { server.takeRequest() }
            server.reply(fixture("direct-groups"))
            server.reply("{}")
            val directory = GroupDirectory(client.permissionGroups().associateBy { it.id }, emptyList())
            assertTrue(directory.allows(group(12), 6))
            val post = server.takeRequest()
            assertEquals("/api/v1/register", post.url.encodedPath)
            assertTrue(post.body!!.utf8().contains("%22realm_user_groups%22"))
            val release = server.takeRequest()
            assertEquals("DELETE", release.method)
            assertTrue(release.body!!.utf8().contains("queue_id=membership-check"))
            server.reply(fixture("direct-groups").replace("realm_user_groups", "missing"))
            server.reply("{}")
            assertTrue(runCatching { client.permissionGroups() }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            assertEquals("DELETE", server.takeRequest().method)
            server.reply("""{"messages":[],"found_oldest":true}""")
            val chat = Conversation.Direct.of(listOf(Person(3, "Theo")), client.me)
            assertFalse(client.messages(Feed.Chat(chat)).newest)
        }
    }

    @Test fun `demo checks exact previous DM audiences separately from permission to authorize`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val people = client.people().associateBy(Person::id)
        fun chat(vararg ids: Long) = Conversation.Direct.of(ids.map(people::getValue), client.me)
        suspend fun send(to: Conversation.Direct) = client.send(to, "Test", java.util.UUID.randomUUID())
        val everyone = GroupPermission(emptySet(), setOf(9))
        val nobody = GroupPermission(emptySet(), setOf(8))
        client.setOrganizationPermission(OrganizationRule.StartDirect, everyone, nobody)
        send(chat(3))
        send(chat(5, 4))
        assertTrue(runCatching { send(chat(4)) }.exceptionOrNull() is ChatFailure)
        assertTrue(runCatching { send(chat(3, 4)) }.exceptionOrNull() is ChatFailure)
        client.setOrganizationPermission(OrganizationRule.Direct, everyone, nobody)
        assertTrue(runCatching { send(chat(3)) }.exceptionOrNull() is ChatFailure)
        assertTrue(send(chat(1)) > 0)
        assertTrue(send(chat(7)) > 0)
    }

    @Test fun `message permissions update independently and move history can omit all content`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("message-policy-queue"))
            server.reply(fixture("message-policy-events"))
            server.reply("{}")
            val (initial, updated) = withTimeout(5_000) { client.changes().take(2).toList() }
                .map { it.filterIsInstance<Change.MessageRules>().single().policy }
            fun group(id: Long) = GroupPermission(emptySet(), setOf(id))
            assertEquals(MessagePolicy(525, editing = true, editLimit = 120, deleteLimit = 600, history = HistoryAccess.Moves,
                broadcast = GroupPermission(setOf(1), setOf(12)),
                move = MovePolicy(MoveGroups(group(11), group(10), GroupPermission(setOf(2), setOf(12))), withinLimit = 3600, acrossLimit = 600),
                delete = DeleteGroups(group(10), GroupPermission(setOf(1), setOf(11)))), initial)
            assertEquals(MessagePolicy(525, receipts = true, delete = DeleteGroups(GroupPermission(setOf(2), emptySet()), group(8)),
                broadcast = group(8),
                move = MovePolicy(MoveGroups(group(11), GroupPermission(setOf(1), emptySet()), group(8)), acrossLimit = 120)), updated)
            repeat(3) { server.takeRequest() }
            server.reply(fixture("move-history"))
            val moves = client.revisions(109)
            assertEquals("true", server.takeRequest().url.queryParameter("allow_empty_topic_name"))
            assertEquals(listOf("Inbox layout", "", "Review"), moves.map { it.topic })
            assertTrue(moves.all { it.source == null })
            assertEquals(20L, moves[1].previousChannel)
            assertEquals(30L, moves[1].channel)
            server.reply(fixture("moved-messages"))
            val messages = client.messages(Feed.Recent).messages
            assertTrue(messages.all { it.moved })
            assertEquals(listOf(false, true), messages.map { it.edited })
            server.reply(fixture("message-permission-channel"))
            val channel = client.channelInfo(30)
            assertEquals(DeleteGroups(group(12), GroupPermission(setOf(1), setOf(10))), channel.delete)
            assertEquals(MoveGroups(group(11), group(10), group(12)), channel.move)
            assertEquals(group(9), channel.post)
            assertEquals(group(11), channel.createTopic)
            repeat(2) { server.takeRequest() }
            server.reply(fixture("messages"))
            client.messages(Feed.Chat(Conversation.Thread(channel.channel, "Build")), Position.Oldest, 1)
            val query = server.takeRequest().url
            assertEquals("oldest", query.queryParameter("anchor"))
            assertEquals("0", query.queryParameter("num_before"))
            assertEquals("1", query.queryParameter("num_after"))
        }
    }

    @Test fun `edit snapshots bind the raw content to the author and exact conversation`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val raw = fixture("message-source")
            server.reply(raw.replace("Inbox layout", ""))
            assertEquals(MessageInfo.Source("Hello", Conversation.Thread(Channel(20, "design"), "").key), client.editSource(109))
            val request = server.takeRequest().url
            assertEquals("/api/v1/messages/109", request.encodedPath)
            assertEquals("false", request.queryParameter("apply_markdown"))
            assertEquals("true", request.queryParameter("allow_empty_topic_name"))
            for (bad in listOf(raw.replace("109", "110"), raw.replace("text/x-markdown", "text/html"),
                raw.replace("\"sender_id\":1", "\"sender_id\":2"))) {
                server.reply(bad)
                assertTrue(runCatching { client.editSource(109) }.exceptionOrNull() is ChatFailure)
            }
        }
    }

    @Test fun `editing uses raw Markdown and the hash of the unmodified original`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 379)
            server.reply(fixture("message-source"))
            val original = client.source(109)
            assertEquals("false", server.takeRequest().url.queryParameter("apply_markdown"))
            server.reply(fixture("message-source"))
            assertTrue(runCatching { client.source(110) }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            server.reply(fixture("message-source").replace("text/x-markdown", "text/html"))
            assertTrue(runCatching { client.source(109) }.exceptionOrNull() is ChatFailure)
            server.takeRequest()
            server.reply("""{"result":"success"}""")
            client.change(109, MessageChange.Edit(original, "new & improved"))
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("/api/v1/messages/109", patch.url.encodedPath)
            assertEquals("content=new+%26+improved&prev_content_sha256=185f8db32271fe25f561a6fc938b2e264306ec304eda518007d1764826381969", patch.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.change(109, MessageChange.Edit(original, ""))
            val clear = server.takeRequest()
            assertEquals("PATCH", clear.method)
            assertEquals("content=&prev_content_sha256=185f8db32271fe25f561a6fc938b2e264306ec304eda518007d1764826381969", clear.body!!.utf8())
            server.registerLevel(client, 378)
            server.reply("""{"result":"success"}""")
            client.change(109, MessageChange.Edit(original, ""))
            assertEquals("content=", server.takeRequest().body!!.utf8())
            server.reply(fixture("edit-history"))
            assertEquals(listOf("Hi", "Hello"), client.revisions(109).map { it.source })
        }
    }

    @Test fun `demo clearing an action keeps the original message and revisions instead of deleting it`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val chat = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        val original = "/me waves"
        val id = client.send(chat, original)
        suspend fun row() = client.messages(Feed.Chat(chat)).messages.single { it.id == id }
        val before = row()
        assertTrue(before.action)
        client.change(id, MessageChange.Edit(original, ""))
        val after = row()
        assertEquals(before.sender, after.sender)
        assertEquals(before.timestamp, after.timestamp)
        assertTrue(after.edited)
        assertFalse(after.action)
        assertEquals("(deleted)", after.preview)
        assertEquals(listOf(original, "(deleted)"), client.revisions(id).map { it.source })
    }

    @Test fun `receipt snapshots only request IDs without fetching an organization directory`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("readers"))
            assertEquals(setOf(2L, 6L), client.readers(109))
            assertEquals("/api/v1/messages/109/read_receipts", server.takeRequest().url.encodedPath)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `demo receipts respect private channels direct participants read state and sharing privacy`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertEquals(setOf(2L, 3L), demo.readers(106))
        assertEquals(setOf(1L, 4L), demo.readers(105))
        assertTrue(demo.readers(112).isEmpty())
        demo.markRead(listOf(112))
        assertEquals(setOf(1L), demo.readers(112))
        demo.setPrivacy(Privacy.ReadReceipts, false)
        assertTrue(demo.readers(112).isEmpty())
        assertEquals(setOf(4L), demo.readers(105))
    }

    @Test fun `reactions keep namespace and flags target a single message`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            val messages = client.messages(Feed.Recent).messages
            server.takeRequest()
            assertTrue(messages.single { it.id == 110L }.starred)
            val emoji = messages.last().reactions.single().emoji
            assertEquals("🎉", emoji.label)
            for (add in listOf(true, false)) {
                server.reply("""{"result":"success"}""")
                client.change(113, MessageChange.React(emoji, add))
                val request = server.takeRequest()
                assertEquals(if (add) "POST" else "DELETE", request.method)
                assertEquals("/api/v1/messages/113/reactions", request.url.encodedPath)
                assertEquals("emoji_name=tada&emoji_code=1f389&reaction_type=unicode_emoji", request.body!!.utf8())
            }
            server.reply("""{"result":"success"}""")
            client.change(113, MessageChange.Unread)
            assertEquals("op=remove&flag=read&messages=%5B113%5D", server.takeRequest().body!!.utf8())
            for (op in listOf("add", "remove")) {
                server.reply("""{"result":"success"}""")
                client.change(113, MessageChange.Collapse(op == "add"))
                assertEquals("op=$op&flag=collapsed&messages=%5B113%5D", server.takeRequest().body!!.utf8())
            }
            server.reply(fixture("messages").replace("\"has_alert_word\"", "\"collapsed\",\"has_alert_word\""))
            val collapsed = client.messages(Feed.Recent).messages.single { it.collapsed }
            assertEquals(113L, collapsed.id)
            assertTrue(collapsed.alerted)
            server.takeRequest()
            server.reply("""{"result":"success"}""")
            client.change(109, MessageChange.Delete)
            val deleted = server.takeRequest()
            assertEquals("DELETE", deleted.method)
            assertEquals("/api/v1/messages/109", deleted.url.encodedPath)
        }
    }

    @Test fun `successful flag response can skip a single unread request by channel ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("flag-skipped"))
            val error = runCatching { client.change(113, MessageChange.Unread) }.exceptionOrNull()
            assertEquals(Problem.Unsubscribed, (error as ChatFailure).problem)
        }
    }

    @Test fun `legacy search aliases are shared by reads and flag changes without broadening unsupported filters`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue").replace("530", "176"))
            server.reply("""{"result":"success"}""")
            withTimeout(5_000) { client.changes().take(1).toList() }
            repeat(2) { server.takeRequest() }
            val feed = Feed.Results(Search("channel:20 -channels:web-public id:109"))
            val expected = """[{"operator":"stream","operand":20},{"operator":"streams","operand":"web-public","negated":true},{"operator":"id","operand":"109"}]"""
            server.reply(fixture("messages"))
            client.messages(feed)
            assertEquals(expected, server.takeRequest().url.queryParameter("narrow"))
            server.reply(fixture("flag-batch").replace("\"found_newest\":false", "\"found_newest\":true"))
            client.markRange(feed, true, null)
            val form = java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8")
            assertTrue("narrow=$expected&" in form)
            server.reply(fixture("messages"))
            client.messages(Feed.Results(Search("is:dm dm:4,5")))
            assertEquals("""[{"operator":"is","operand":"private"},{"operator":"pm-with","operand":[4,5]}]""",
                server.takeRequest().url.queryParameter("narrow"))
            val unsupported = Feed.Results(Search("-dm-including:4"))
            assertTrue(runCatching { client.markRange(unsupported, true, null) }.exceptionOrNull() is ChatFailure)
            assertEquals(6, server.requestCount)
        }
    }

    @Test fun `channel type searches follow live archive and access changes and exclude private channels and DMs`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun ids(text: String) = client.messages(Feed.Results(Search(text))).messages.map { it.id }
        val design = client.channelInfo(20)
        assertEquals(listOf(105L, 106L, 112L), ids("-channels:public"))
        assertEquals(listOf(113L), ids("channels:public has:reaction"))
        assertTrue(ids("channels:web-public").isEmpty())
        val messages = ids("channel:design")
        client.editChannel(design, design.copy(webPublic = true))
        assertEquals(messages, ids("channels:web-public"))
        client.archive(20, true)
        assertEquals(messages, ids("channels:archived"))
        assertTrue(ids("-channels:archived has:reaction").isEmpty())
        client.archive(20, false)
        assertTrue(ids("streams:archived").isEmpty())
    }

    @Test fun `emoticons translate only for new renderings and never change raw Markdown`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val text = "Hello :) <3 `:)` **:P** x:) :/path https://example.org :)!"
        assertEquals("Hello :) <3 :) :P x:) :/path https://example.org :)!", MessageBody(client.render(text)).preview)
        client.setPreference(Preference.Emoticons, Setting.Toggle(true))
        assertEquals("🙂 🙂 🙁 ❤️ 😐 😕 😉 😄 😮 😮 😛 😛", MessageBody(client.render(":) (: :( <3 :| :/ ;) :D :o :O :p :P")).preview)
        val target = Conversation.Thread(Channel(20, "design"), "Smile")
        val id = client.send(target, text)
        client.setPreference(Preference.Emoticons, Setting.Toggle(false))
        assertEquals(text, client.source(id))
        assertEquals("Hello 🙂 ❤️ :) 😛 x:) :/path https://example.org 🙂!", client.messages(Feed.Chat(target)).messages.single().preview)
        assertEquals(":)", MessageBody(client.render(":)")).preview)
    }

    @Test fun `demo shortcodes resolve aliases and prefer custom emoji without modifying code`() {
        val custom = CustomEmoji("33", "apple", "/user_avatars/1/emoji/images/apple.png", null, false, 1)
        val html = localMarkdown(":apple: :pineapple: :+1: :thumbs_up: `:smile:` :flag_åland_islands: :unknown:",
            custom = mapOf("apple" to custom))
        assertTrue(custom.source in html)
        assertEquals(":apple: 🍍 👍 👍 :smile: 🇦🇽 :unknown:", MessageBody(html).preview)
    }

    @Test fun `demo Markdown links distinguish channels, topics, exact messages and empty topics`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val text = "#**design** #**design>Inbox layout** #**design>Inbox layout@109** #**general>** `#**support**` #**unknown**"
        val body = MessageBody(client.render(text))
        val links = (body.blocks.single() as Block.Paragraph).spans.mapNotNull { it.href }.distinct()
        assertEquals(listOf(ConversationLink.ChannelLink(20, null), ConversationLink.Anchored(113, false, null),
            ConversationLink.Anchored(109, true, null), ConversationLink.ChannelLink(10, "")),
            links.map { conversationLink(it, client.webOrigin) })
        assertTrue("#general > general chat" in body.preview)
        assertTrue("#**support**" in body.preview)
    }

    @Test fun `search preserves phrases, negation, numeric sender and URL text`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            client.messages(Feed.Results(Search("channel:design topic:\"Inbox layout\" -has:image sender:me https://example.org \"dark mode\"")))
            val url = server.takeRequest().url
            assertEquals("""[{"operator":"channel","operand":"design"},{"operator":"topic","operand":"Inbox layout"},{"operator":"has","operand":"image","negated":true},{"operator":"sender","operand":1},{"operator":"search","operand":"https://example.org \"dark mode\""}]""",
                url.queryParameter("narrow"))
            server.reply(fixture("messages").replace("\"found_newest\":true", "\"found_newest\":false"))
            val thread = Feed.Chat(Conversation.Thread(Channel(20, "design"), "Inbox layout"))
            assertFalse(client.messages(thread, Position.Around(109)).newest)
            val target = server.takeRequest().url
            assertEquals("109", target.queryParameter("anchor"))
            assertEquals("true", target.queryParameter("include_anchor"))
            assertEquals("37", target.queryParameter("num_after"))
            server.reply(fixture("messages"))
            client.messages(thread, Position.After(113))
            val after = server.takeRequest().url
            assertEquals("false", after.queryParameter("include_anchor"))
            assertEquals("0", after.queryParameter("num_before"))
            assertEquals("75", after.queryParameter("num_after"))
        }
    }

    @Test fun `shared dynamic DM links retain all participants and filters on the wire and after deletion`() = runBlocking {
        val url = "https://demo.example.org/#narrow/with/999/dm/1,4,5-group/-sender/4"
        val query = Feed.Results(ExternalConversation.parse(url)!!.search!!)
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            client.messages(query)
            assertEquals("""[{"operator":"with","operand":999},{"operator":"dm","operand":[1,4,5]},{"operator":"sender","operand":4,"negated":true}]""",
                server.takeRequest().url.queryParameter("narrow"))
        }
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertEquals(listOf(105L), demo.messages(query).messages.map { it.id })
        val missing = ExternalConversation.parse("https://demo.example.org/#narrow/with/999/-sender/4")!!.search!!
        assertTrue(runCatching { demo.messages(Feed.Results(missing)) }.exceptionOrNull() is ChatFailure)
    }

    @Test fun `with keeps fallback terms on the wire and follows only the matching conversation in demo`() = runBlocking {
        val query = Feed.Results(Search("channel:20 topic:\"Inbox layout\" with:109 -sender:6"))
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            client.messages(query)
            assertEquals("""[{"operator":"channel","operand":20},{"operator":"topic","operand":"Inbox layout"},{"operator":"with","operand":109},{"operator":"sender","operand":6,"negated":true}]""",
                server.takeRequest().url.queryParameter("narrow"))
        }
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertEquals(listOf(108L, 109L, 113L), client.messages(query).messages.map { it.id })
        val old = client.messageConversation(109) as Conversation.Thread
        val new = Conversation.Thread(Channel(30, "engineering"), "Review")
        client.move(Move(109, old, new, MoveRange.One))
        assertEquals(listOf(109L), client.messages(query).messages.map { it.id })
        client.deleteTopic(new)
        assertEquals(listOf(108L, 113L), client.messages(query).messages.map { it.id })
        assertTrue(runCatching { client.messages(Feed.Results(Search("channel:20 with:109"))) }.exceptionOrNull() is ChatFailure)
        assertEquals(listOf(112L), client.messages(Feed.Results(Search("channel:20 with:112"))).messages.map { it.id })
    }

    @Test fun `conversation search sends exact topic and DM identities with numeric id filters and separate anchors`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val channel = Channel(20, "design")
            val dm = Conversation.Direct.of(listOf(Person(4, "Robin"), client.me, Person(2, "Sam")), client.me)
            for (chat in listOf(Conversation.Thread(channel, ""), Conversation.Thread(channel, "\" -sender:me"), dm)) {
                val query = Search("near:109 -id:111", chat)
                server.reply(fixture("messages"))
                client.messages(Feed.Results(query), query.initialPosition()!!)
                val url = server.takeRequest().url
                assertEquals("109", url.queryParameter("anchor"))
                val expected = Feed.Chat(chat).narrow(client.me).toString().dropLast(1) +
                    """,{"operator":"id","operand":111,"negated":true}]"""
                assertEquals(expected, url.queryParameter("narrow"))
            }
        }
    }

    @Test fun `computed message anchors use the same narrow, include context and send dates as instants`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val feed = Feed.ChannelHistory(Channel(20, "design"))
            for (position in listOf(Position.FirstUnread, Position.Date(1767071500))) {
                server.reply(fixture("message-anchor"))
                val page = client.messages(feed, position)
                assertEquals(111L, page.anchor)
                assertFalse(page.newest)
                assertFalse(page.oldest)
                val url = server.takeRequest().url
                assertEquals("""[{"operator":"channel","operand":20}]""", url.queryParameter("narrow"))
                assertEquals("37", url.queryParameter("num_before"))
                assertEquals("37", url.queryParameter("num_after"))
                assertEquals("true", url.queryParameter("include_anchor"))
                assertEquals(if (position is Position.Date) "date" else "first_unread", url.queryParameter("anchor"))
                assertEquals(if (position is Position.Date) "2025-12-30T05:11:40Z" else null, url.queryParameter("anchor_date"))
            }
            server.reply(fixture("message-anchor"))
            assertEquals(111L, client.messages(feed, Position.FirstUnread, 3).anchor)
            val check = server.takeRequest().url
            assertEquals("first_unread", check.queryParameter("anchor"))
            assertEquals("1", check.queryParameter("num_before"))
            assertEquals("1", check.queryParameter("num_after"))
            assertEquals("true", check.queryParameter("include_anchor"))
        }
    }

    @Test fun `demo anchors around unread and date boundaries and falls back to newest when caught up`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val feed = Feed.ChannelHistory(Channel(20, "design"))
        val unread = client.messages(feed, Position.FirstUnread, 3)
        assertEquals(111L, unread.anchor)
        assertEquals(listOf(109L, 111L, 113L), unread.messages.map { it.id })
        val at = unread.messages.first().timestamp
        assertEquals(109L, client.messages(feed, Position.Date(at)).anchor)
        assertEquals(111L, client.messages(feed, Position.Date(at + 1)).anchor)
        client.markRange(feed, true)
        val latest = client.messages(feed, Position.FirstUnread, 3)
        assertNull(latest.anchor)
        assertEquals(113L, latest.messages.single().id)
    }

    @Test fun `topic links retain server labels and order and accept legacy URL lists without trusting malformed targets`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("topic-links"))
            val (review, older, plan) = client.messages(Feed.Recent).messages
            assertEquals(listOf("#21", "DOC-3"), review.topicUrls.map { it.label })
            assertEquals(listOf("https://issues.example.org/21", "https://docs.example.org/3"), review.topicUrls.map { it.url })
            assertEquals("issues.example.org", older.topicUrls.single().label)
            assertEquals("https://issues.example.org/9", plan.topicUrls.single().url)
            assertEquals("Ready to review.", review.preview)
            val invalid = fixture("topic-links").replace("https://issues.example.org/21", "javascript:alert(1)")
                .replace("Review #21 and DOC-3", "Renamed").replace("https://issues.example.org/8", "https://example.org@bad.example.org/")
                .replace("https://issues.example.org/9", "https://example.org:90000/")
            server.reply(invalid)
            assertTrue(client.messages(Feed.Recent).messages.all { it.topicUrls.isEmpty() })
        }
    }

    @Test fun `demo recomputes topic name links after moves and linkifier changes`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val chat = Conversation.Thread(Channel(20, "design"), "Release #21 and DOC-3")
        val id = demo.send(chat, "Details")
        suspend fun links(to: Conversation.Thread) = demo.messages(Feed.Chat(to)).messages.topicUrls(to).map { it.label }
        assertEquals(listOf("#21", "DOC-3"), links(chat))
        demo.changeLinkifiers(LinkifierChange.Remove(8), 525)
        assertEquals(listOf("DOC-3"), links(chat))
        val next = chat.copy(topic = "Review DOC-7")
        demo.move(Move(id, chat, next, MoveRange.One))
        assertEquals(listOf("DOC-7"), links(next))
    }

    @Test fun `demo sender pictures use the latest profile version and disappear with profile deletion`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun row(sender: Long) = demo.messages(Feed.Recent).messages.first { it.sender.id == sender }
        val picture = requireNotNull(row(2).senderAvatar(demo.organization))
        val bytes = java.io.ByteArrayOutputStream()
        demo.downloadSenderAvatar(picture, bytes)
        assertTrue(bytes.size() > 0)
        demo.updateUser(2, UserMutation.Deactivate(delete = setOf(UserDeletion.Profile)))
        assertNull(row(2).avatar)
        assertNull(demo.userStatus(2).emoji)
        val first = requireNotNull(demo.setAvatar(byteArrayOf(1)))
        assertEquals(first, row(1).avatar)
        val next = requireNotNull(demo.setAvatar(byteArrayOf(2)))
        assertNotEquals(first, next)
        assertEquals(next, row(1).avatar)
        demo.setAvatar(null)
        assertNull(row(1).avatar)
    }

    @Test fun `ordinary messages retain sender pictures and fetch without credentials or redirects`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val path = "/user_avatars/1/maya.png?v=1"
            server.reply(fixture("messages"))
            val rows = client.messages(Feed.Recent).messages
            server.takeRequest()
            val author = rows.filter { it.sender.id == 2L }
            assertEquals(listOf(path, path), author.map { it.senderAvatar(client.organization) })
            assertNull(rows.first().senderAvatar(client.organization))
            val output = java.io.ByteArrayOutputStream()
            server.reply("picture")
            client.downloadSenderAvatar(path, output)
            assertEquals("picture", output.toString())
            val request = server.takeRequest()
            assertEquals("/user_avatars/1/maya.png", request.url.encodedPath)
            assertEquals("v=1", request.url.query)
            assertNull(request.headers["Authorization"])
            assertNull(request.headers["Cookie"])
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/other").build())
            server.reply("unexpected")
            for (url in listOf(path, "//other.example.org$path", "/user_avatars/../me")) {
                assertTrue(runCatching { client.downloadSenderAvatar(url, output) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(4, server.requestCount)
            assertEquals("picture", output.toString())
        }
    }

    @Test fun `only server flagged actions insert a native author across highlighted text runs`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("action-messages"))
            val (action, literal) = client.messages(Feed.Results(Search("sketch"))).messages
            assertEquals("Maya <Chen> drew a sketch More later.", action.preview)
            assertTrue(action.html.startsWith("<p>/me drew"))
            val spans = (action.body.blocks.first() as Block.Paragraph).spans
            assertEquals(Run("Maya <Chen>", bold = true, mention = 2L), spans.first())
            assertTrue(spans.last().bold && spans.last().highlight)
            assertEquals("/me as literal text", literal.preview)
            assertFalse(literal.body.action)
            assertEquals("/user_avatars/1/maya.png?v=2", action.senderAvatar(client.organization))
            assertNull(action.copy(collapsed = true).senderAvatar(client.organization))
            for (url in listOf("https://other.example.org/user_avatars/1/a.png", "/user_avatars/../me", "//host/user_avatars/1/a.png"))
                assertNull(action.copy(avatar = url).senderAvatar(client.organization))
        }
    }

    @Test fun `demo edits toggle actions without altering the underlying Markdown`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val chat = Conversation.Direct.of(listOf(demo.me), demo.me)
        val text = "/me **waves**"
        val id = demo.send(chat, text)
        suspend fun last() = demo.messages(Feed.Chat(chat)).messages.last()
        assertEquals("Alex Miller waves", last().preview)
        assertEquals(text, demo.source(id))
        demo.change(id, MessageChange.Edit(text, "`/me waves`"))
        assertFalse(last().body.action)
        assertEquals("/me waves", last().preview)
        demo.change(id, MessageChange.Edit("`/me waves`", text))
        assertTrue(last().body.action)
        assertEquals(text, demo.revisions(id).last().source)
    }

    @Test fun `keyword results style server matches without changing message or conversation identity`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("search-matches"))
            val (hit, fallback) = client.messages(Feed.Results(Search("sketch"))).messages
            assertEquals("/user_avatars/1/alex.png?v=3", hit.senderAvatar(client.organization))
            val topic = (hit.conversation as Conversation.Thread).topic
            assertEquals("📐 A & B: sketch", topic)
            assertEquals("sketch", topic.substring(hit.topicMatches.single()))
            val run = (hit.body.blocks.first() as Block.Paragraph).spans.last()
            assertTrue(run.bold && run.highlight)
            assertEquals("sketch", run.text)
            assertEquals("sketch()", (hit.body.blocks.last() as Block.Code).text)
            assertFalse(hit.html.contains("highlight"))
            assertTrue(fallback.topicMatches.isEmpty())
            assertEquals("Second sketch", fallback.preview)
            server.reply(fixture("search-matches"))
            val normal = client.messages(Feed.Chat(hit.conversation)).messages.first()
            assertNull(normal.match)
            assertEquals(hit.avatar, normal.avatar)
            assertEquals(hit.html, normal.html)
        }
    }

    @Test fun `web DM inclusion lists become one term per person for searches and flag updates`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val view = demo.views().single { it.name == "Lunch group" }
        val feed = Feed.Results(view.query!!)
        val expected = """[{"operator":"dm-including","operand":4},{"operator":"dm-including","operand":5},{"operator":"sender","operand":4,"negated":true}]"""
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 530)
            server.reply(fixture("messages"))
            client.messages(feed)
            assertEquals(expected, server.takeRequest().url.queryParameter("narrow"))
            server.reply("""{"last_processed_id":113,"found_newest":true}""")
            client.markRange(feed, true, null)
            assertTrue("narrow=$expected&" in java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8"))
            val query = ExternalConversation.parse("https://demo.example.org/#${view.fragment}/near/105")!!.search!!
            server.reply(fixture("messages"))
            client.messages(Feed.Results(query), query.initialPosition()!!)
            val request = server.takeRequest().url
            assertEquals("105", request.queryParameter("anchor"))
            assertEquals(expected, request.queryParameter("narrow"))
        }
        assertEquals(listOf(105L), demo.messages(feed).messages.map { it.id })
        assertTrue(demo.messages(Feed.Results(Search("dm-including:3,4"))).messages.isEmpty())
        assertEquals(listOf(112L), demo.messages(Feed.Results(Search("is:dm -dm-including:4,5"))).messages.map { it.id })
        val group = Conversation.Direct.of(listOf(Person(3, "Theo"), Person(4, "Sam"), Person(5, "Nora")), demo.me)
        val extra = demo.send(group, "Lunch")
        assertEquals(listOf(105L, extra), demo.messages(feed).messages.map { it.id })
        assertEquals(listOf(105L), demo.messages(Feed.Results(Search("dm:4,5"))).messages.map { it.id })
        val excluded = Search("dm-including:4,5 -dm:4,5 -dm:3")
        val link = ExternalConversation.parse("https://demo.example.org/#${excluded.viewFragment(emptyList(), 1)}")!!
        assertTrue(link.matches(WorkspaceId("https://demo.example.org", 1)))
        val reopened = Feed.Results(link.search!!)
        assertEquals(listOf(extra), demo.messages(reopened).messages.map { it.id })
        assertEquals("""[{"operator":"dm-including","operand":4},{"operator":"dm-including","operand":5},{"operator":"dm","operand":[1,4,5],"negated":true},{"operator":"dm","operand":[1,3],"negated":true}]""",
            reopened.narrow(demo.me, 530).toString())
    }

    @Test fun `people narrows use numeric identities and demo distinguishes DM audiences and direct mentions`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            client.messages(Feed.Results(Search("dm-including:4 -sender:me mentions:2")))
            assertEquals("""[{"operator":"dm-including","operand":4},{"operator":"sender","operand":1,"negated":true},{"operator":"mentions","operand":2}]""",
                server.takeRequest().url.queryParameter("narrow"))
        }
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        suspend fun ids(text: String) = client.messages(Feed.Results(Search(text))).messages.map { it.id }
        assertEquals(listOf(105L), ids("dm:5,4"))
        assertEquals(listOf(105L), ids("dm-including:sam@example.org"))
        assertTrue(ids("dm:4").isEmpty())
        assertEquals(listOf(105L, 112L), ids("dm-including:me"))
        val chat = client.messageConversation(109)
        client.send(chat, "@_**Maya Chen|2**")
        val visible = client.send(chat, "@**Maya Chen|2**")
        assertEquals(listOf(visible), ids("mentions:2"))
    }

    @Test fun `demo search reflects changes and paginates both directions around a hit`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val hit = client.messages(Feed.Results(Search("mockups"))).messages.single()
        assertTrue((hit.body.blocks.first() as Block.Paragraph).spans.any { it.text == "mockups" && it.highlight })
        assertTrue(client.messages(Feed.Results(Search("Inbox layout"))).messages.all { it.topicMatches.single() == 0..11 })
        // Only the visible URL matches, never href or thumbnail markup.
        assertEquals(100L, client.messages(Feed.Results(Search("user_uploads"))).messages.single().id)
        val stars = Feed.Results(Search("is:starred"))
        assertEquals(110L, client.messages(stars).messages.single().id)
        client.change(110, MessageChange.Star(false))
        assertTrue(client.messages(stars).messages.isEmpty())
        val query = Feed.Results(Search("channel:design topic:\"Inbox layout\""))
        val inbox = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        assertEquals(109L, client.messages(Feed.Results(Search("id:109", inbox))).messages.single().id)
        assertTrue(client.messages(Feed.Results(Search("id:110", inbox))).messages.isEmpty())
        val page = client.messages(query, Position.Around(109), 3)
        assertEquals(listOf(108L, 109L, 111L), page.messages.map { it.id })
        assertFalse(page.newest)
        assertEquals(113L, client.messages(query, Position.After(111)).messages.single().id)
        assertEquals(108L, client.messages(query, Position.Before(109)).messages.single().id)
    }

    @Test fun `animated thumbnails use the advertised variant only on verified images from level 273`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 273)
            val variant = client.animatedThumbnailFormat.value
            assertEquals("840x560-anim.webp", variant)
            assertNull(client.pendingThumbnailFormat.value)
            server.reply(fixture("animated-images"))
            val rows = client.messages(Feed.Recent).messages
            server.takeRequest()
            assertEquals(listOf(201L, 202L), rows.map { it.id })
            for (row in rows) {
                // Both a bare image link and an inline Markdown image carry the thumbnail on a run.
                val image = (row.body.blocks.single() as Block.Paragraph).spans.single().image!!
                val still = Thumbnail.from(image, client.organization)!!
                val animated = Thumbnail.animation(image, client.organization, variant)!!
                assertEquals(still.file, animated.file)
                assertEquals(image.src.removeSuffix(".webp") + "-anim.webp", animated.path)
                server.reply("synthetic bytes")
                client.thumbnail(animated, java.io.ByteArrayOutputStream())
                val request = server.takeRequest()
                assertEquals(animated.path, request.url.encodedPath)
                assertNotNull(request.headers["Authorization"])
                for (bad in listOf(image.copy(animated = false), image.copy(pending = true), image.copy(src = ""),
                    image.copy(src = "https://elsewhere.example.org${image.src}"), image.copy(original = "/user_uploads/1/other.gif"))) {
                    assertNull(Thumbnail.animation(bad, client.organization, variant))
                }
                assertNull(Thumbnail.animation(image, client.organization, "../other.gif"))
            }
            assertNull(listOf(ThumbnailFormat("840x560-anim.webp", "webp", null, 840, 560),
                ThumbnailFormat("../a.webp", "webp", true, 840, 560),
                ThumbnailFormat("4096x4096-anim.webp", "webp", true, 4096, 4096)).preferredAnimation())
            server.registerLevel(client, 272)
            assertNull(client.animatedThumbnailFormat.value)
        }
    }

    @Test fun `placeholder status uses the authenticated encoded upload path and an advertised still from level 479`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 479)
            assertEquals("840x560.webp", client.pendingThumbnailFormat.value)
            server.reply(fixture("messages").replace("mono.png", "mono%20%23.png"))
            val image = client.messages(Feed.Recent).messages.first { it.id == 103L }.body.blocks.filterIsInstance<Block.ImagePreview>().last().image
            server.takeRequest()
            val pending = Thumbnail.from(image, client.organization, client.pendingThumbnailFormat.value)!!
            assertTrue(pending.pending)
            for (ready in listOf(false, true)) {
                server.reply(fixture("thumbnail-status").replace("true", ready.toString()))
                assertEquals(ready, client.thumbnailReady(pending))
                val request = server.takeRequest()
                assertEquals("GET", request.method)
                assertEquals("/api/v1/thumbnail/status/1/demo/design/mono%20%23.png", request.url.encodedPath)
                assertNotNull(request.headers["Authorization"])
            }
            server.reply("image bytes")
            client.thumbnail(pending, java.io.ByteArrayOutputStream())
            assertEquals("/user_uploads/thumbnail/1/demo/design/mono%20%23.png/840x560.webp", server.takeRequest().url.encodedPath)
            server.registerLevel(client, 478)
            assertNull(client.pendingThumbnailFormat.value)
            val before = server.requestCount
            assertEquals(Problem.Forbidden, (runCatching { client.thumbnailReady(pending) }.exceptionOrNull() as ChatFailure).problem)
            assertEquals(before, server.requestCount)
        }
    }

    @Test fun `only the matching thumbnail path receives credentials, even when storage is on the same origin`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("messages"))
            val body = client.messages(Feed.Recent).messages.first { it.id == 103L }.body
            server.takeRequest()
            val image = body.blocks.filterIsInstance<Block.ImagePreview>().first().image
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/blob").build())
            server.reply("image bytes")
            val out = java.io.ByteArrayOutputStream()
            client.thumbnail(Thumbnail.from(image, client.organization)!!, out)
            val request = server.takeRequest()
            assertEquals(image.src, request.url.encodedPath)
            assertNotNull(request.headers["Authorization"])
            assertNull(server.takeRequest().headers["Authorization"])
            assertEquals("image bytes", out.toString("UTF-8"))
        }
    }

    @Test fun `link preview visibility syncs by message and preserves original text`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply("""{"result":"success"}""")
            assertTrue(Change.CanHideLinkPreviews in client.changes().take(1).toList().single())
            repeat(2) { server.takeRequest() }
            for (op in listOf("add", "remove")) {
                server.reply("""{"result":"success"}""")
                client.change(104, MessageChange.HidePreviews(op == "add"))
                assertEquals("op=$op&flag=hide_link_previews&messages=%5B104%5D", server.takeRequest().body!!.utf8())
            }
            server.reply(fixture("messages").replace("\"read\"", "\"read\",\"hide_link_previews\""))
            val message = client.messages(Feed.Recent).messages.first { it.id == 104L }
            assertTrue(message.previewsHidden && message.body.hasLinkPreviews)
            assertTrue(message.body.blocks.single() is Block.Paragraph)
            val shown = message.copy(previewsHidden = false).body
            assertEquals("Northside Coffee", (shown.blocks.last() as Block.LinkPreview).title)
            assertEquals(shown.preview, message.body.preview)
        }
    }

    @Test fun `demo Motion topic shows the same upload previews in history, feeds and highlighted results`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val members = json.decodeFromString<Members>(fixture("members")).members.associateBy { it.id }
        val design = Channel(20, "design")
        val motion = Conversation.Thread(design, "Motion")
        assertTrue(Topic("Motion", 100) in demo.topics(design))
        val state = Workspace(mutesLoaded = true)
        fun files(row: Message): List<Attachment> {
            assertTrue(state.canPreviewLinkedMedia(row))
            assertFalse(state.copy(mutedUsers = setOf(row.sender.id)).canPreviewLinkedMedia(row))
            return row.body.liveBlocks(demo.uploadHost).filterIsInstance<Block.ImagePreview>().map {
                assertNull(Thumbnail.from(it.image, demo.uploadHost))
                requireNotNull(previewUpload(it.image.original, demo.uploadHost))
            }
        }
        val (sam, helper) = demo.messages(Feed.Chat(motion)).messages
        assertEquals(AccountKind.Human, members.getValue(sam.sender.id).entry().accountKind)
        assertEquals(AccountKind.Bot, members.getValue(helper.sender.id).entry().accountKind)
        assertFalse("/user_uploads/" in sam.html)
        assertTrue("<br>\n<a href=\"user_uploads/" in helper.html)
        assertEquals(listOf("mono.png", "hello.gif"), files(sam).map { it.name })
        val rocket = files(helper).single()
        assertEquals(Attachment("rocket.gif", "/user_uploads/1/demo/gifs/rocket.gif"), rocket)
        assertEquals(files(sam) + rocket, state.copy(messages = listOf(sam, helper)).gallery(demo.uploadHost))
        assertTrue(sam.id in demo.files().files.single { it.attachment.name == "mono.png" }.uses)
        for (feed in listOf(Feed.Recent, Feed.ChannelHistory(design), Feed.Results(Search("rocket")))) {
            val row = demo.messages(feed).messages.single { it.id == helper.id }
            if (feed is Feed.Results) assertTrue(row.body.previewRuns.any { it.highlight })
            assertEquals(listOf(rocket), files(row))
        }
        val images = Downloads(demo, this).inlineImages { write, path ->
            path to java.io.ByteArrayOutputStream().also { write(it) }.toByteArray()
        }
        for (file in files(sam) + rocket) {
            val (path, bytes) = images.image(file, null)
            assertEquals(file.url, path)
            javax.imageio.ImageIO.createImageInputStream(bytes.inputStream()).use { input ->
                val reader = javax.imageio.ImageIO.getImageReaders(input).next()
                try {
                    reader.input = input
                    assertEquals(file.name.endsWith(".gif"), reader.getNumImages(true) > 1)
                } finally { reader.dispose() }
            }
        }
    }

    @Test fun `an unavailable thumbnail falls back to GIF bytes despite generic storage content type`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val file = "/user_uploads/1/demo/gifs/rocket.gif"
            val path = "/user_uploads/thumbnail/1/demo/gifs/rocket.gif/840x560.webp"
            val thumbnail = requireNotNull(Thumbnail.from(InlineImage(file.drop(1), path.drop(1), null), client.uploadHost))
            val bytes = requireNotNull(javaClass.getResourceAsStream("/demo/rocket.gif")).use { it.readBytes() }
            server.enqueue(MockResponse.Builder().code(404).build())
            server.reply(fixture("file-access"))
            server.enqueue(MockResponse.Builder().addHeader("Content-Type", "application/octet-stream")
                .body(okio.Buffer().write(bytes)).build())
            val images = Downloads(client, this).inlineImages { write, source ->
                source to java.io.ByteArrayOutputStream().also { write(it) }.toByteArray()
            }
            val (source, received) = images.image(thumbnail.file, thumbnail)
            assertEquals(file, source)
            assertArrayEquals(bytes, received)
            for (endpoint in listOf(path, "/api/v1$file")) {
                val request = server.takeRequest()
                assertEquals(endpoint, request.url.encodedPath)
                assertNotNull(request.headers["Authorization"])
            }
            assertNull(server.takeRequest().headers["Authorization"])
        }
    }

    @Test fun `preview lookup and signed file use minute timeouts while manual save keeps its original client`() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val seconds = java.util.concurrent.TimeUnit.SECONDS
            val timeouts = java.util.concurrent.CopyOnWriteArrayList<Long>()
            val http = okhttp3.OkHttpClient.Builder().callTimeout(25, seconds).addInterceptor { chain ->
                timeouts.add(seconds.convert(chain.call().timeout().timeoutNanos(), java.util.concurrent.TimeUnit.NANOSECONDS))
                chain.proceed(chain.request())
            }.build()
            val client = DownloadApi(Api(http, server.url("/").toString().dropLast(1), account))
            val file = Attachment("display.png", "/user_uploads/1/a/stored.png")
            val output = java.io.ByteArrayOutputStream()
            for (preview in listOf(true, false)) {
                server.reply(fixture("file-access"))
                server.reply("file")
                if (preview) Downloads(client, this).preview(file, output)
                else client.download(file.url, output) { _, _ -> }
                assertNotNull(server.takeRequest().headers["Authorization"])
                assertNull(server.takeRequest().headers["Authorization"])
            }
            assertEquals("filefile", output.toString("UTF-8"))
            assertEquals(listOf(60L, 60L, 25L, 0L), timeouts)
        }
    }

    @Test fun `temporary access is authenticated once but file requests and redirects never carry account credentials`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("file-access"))
            server.enqueue(MockResponse.Builder().code(302).addHeader("Location", "/blob").build())
            server.reply("hello")
            val progress = mutableListOf<Pair<Long, Long?>>()
            val bytes = java.io.ByteArrayOutputStream()
            client.download("user_uploads/1/ab/cd/type%20scale.txt", bytes) { done, total -> progress.add(done to total) }
            assertEquals("hello", bytes.toString("UTF-8"))
            assertEquals(5L to 5L, progress.last())
            val access = server.takeRequest()
            assertNotNull(access.headers["Authorization"])
            assertEquals("/api/v1/user_uploads/1/ab/cd/type%20scale.txt", access.url.encodedPath)
            for (path in listOf("/user_uploads/temporary/demo-file-access", "/blob")) {
                val file = server.takeRequest()
                assertEquals(path, file.url.encodedPath)
                assertNull(file.headers["Authorization"])
            }
        }
    }

    @Test fun `KaTeX and local previews agree on numbered lines suppressed tags and piecewise functions`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            fun equation(html: String) = (MessageBody(html).blocks.single() as Block.Paragraph).spans.single().math!!
            suspend fun check(name: String, source: String): MathNode {
                val markdown = "```math\n$source\n```"
                server.reply(fixture(name))
                val math = equation(client.render(markdown))
                assertEquals(markdown, math.markdown)
                assertEquals(math, equation(localMarkdown(markdown)))
                return requireNotNull(math.layout)
            }
            val grid = check("math-numbered", """\begin{align}x&=2\\y&=3\notag\\z&=4\tag{A}\\w&=5\end{align}""") as MathNode.Aligned
            assertEquals(listOf("(1)", "", "(A)", "(2)"), grid.labels)
            val cases = check("math-cases", """\begin{cases}x&x>0\\0&x<0\end{cases}""") as MathNode.Matrix
            assertEquals(MatrixFence.Cases, cases.fence)
            assertEquals(2, cases.rows.size)
        }
    }

    @Test fun `KaTeX and local aligned previews share one grid and preserve empty continuation terms`() = runBlocking {
        val source = """\begin{aligned}x+y&=5\\x&=\frac{3}{2}\\y&=5-x\\&=\frac{7}{2}\end{aligned}"""
        val markdown = "```math\n$source\n```"
        fun equation(html: String) = (MessageBody(html).blocks.single() as Block.Paragraph).spans.single().math!!
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("math-aligned"))
            val math = equation(client.render(markdown))
            assertEquals(markdown, math.markdown)
            assertEquals(math, equation(localMarkdown(markdown)))
            val grid = math.layout as MathNode.Aligned
            assertEquals(4, grid.rows.size)
            assertEquals(MathNode.Row(emptyList()), grid.rows.last().first())
            for (row in grid.rows) assertEquals("=", ((row.last() as MathNode.Row).items[1] as MathNode.Glyph).text)
            assertTrue((grid.rows.last().last() as MathNode.Row).items.last() is MathNode.Fraction)
        }
    }

    @Test fun `complex KaTeX annotations and demo previews preserve exactly the same four formulas`() = runBlocking {
        val markdown = javaClass.getResource("/math-katex.md")!!.readText().trimEnd()
        fun equations(html: String) = MessageBody(html).blocks.filterIsInstance<Block.Paragraph>()
            .flatMap { paragraph -> paragraph.spans.mapNotNull { it.math } }
        val local = equations(localMarkdown(markdown))
        assertEquals(listOf(false, true, true, true), local.map { it.display })
        assertTrue(local.all { it.layout == null })
        assertEquals(markdown, "Rotate ${local.first().markdown} by an angle:\n\n" + local.drop(1).joinToString("\n\n") { it.markdown })
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertEquals(local, equations(demo.render(markdown)))
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("math-katex"))
            assertEquals(local, equations(client.render(markdown)))
        }
    }

    @Test fun `KaTeX and local matrix previews preserve signs scripts fractions and exact fenced source`() = runBlocking {
        val source = """A=\begin{bmatrix}1 & -2 \\ x_1 & \frac{3}{4}\end{bmatrix}"""
        val markdown = "```math\n$source\n```"
        fun equation(html: String): MathExpression {
            val body = MessageBody(html)
            val math = (body.blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(markdown, math.markdown)
            return math
        }
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("math-matrix"))
            val math = equation(client.render(markdown))
            assertEquals(math, equation(localMarkdown(markdown)))
            val matrix = (math.layout as MathNode.Row).items.last() as MathNode.Matrix
            assertEquals(MatrixFence.Square, matrix.fence)
            assertEquals(listOf(2, 2), matrix.rows.map { it.size })
            assertEquals("−", ((matrix.rows[0][1] as MathNode.Row).items.first() as MathNode.Glyph).text)
            assertNotNull((matrix.rows[1][0] as MathNode.Scripts).sub)
            assertTrue(matrix.rows[1][1] is MathNode.Fraction)
        }
    }

    @Test fun `exponential series preserves every term and the real domain in local and server math`() = runBlocking {
        val source = """e^x = \sum_{n=0}^{\infty} \frac{x^n}{n!} = 1 + x + \frac{x^2}{2!} + \frac{x^3}{3!} + \cdots + \frac{x^k}{k!} + \frac{1}{k!} \int_{0}^{x} (x - t)^k e^t \, dt, \quad \forall x \in \mathbb{R}"""
        val markdown = "\$\$$source\$\$"
        fun equation(html: String): MathNode.Row {
            val body = MessageBody(html)
            val math = (body.blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(markdown, math.markdown)
            assertFalse(math.display)
            return math.layout as MathNode.Row
        }
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("math-series"))
            val row = equation(client.render(markdown))
            assertEquals(row, equation(localMarkdown(markdown)))
            assertEquals(5, row.items.filterIsInstance<MathNode.Fraction>().size)
            val limits = row.items.filterIsInstance<MathNode.Scripts>().filter { it.sub != null && it.sup != null }
            assertEquals(listOf("∑", "∫"), limits.map { (it.base as MathNode.Glyph).text })
            assertEquals(listOf("∀", "x", "∈", "ℝ"), row.items.takeLast(4).map { (it as MathNode.Glyph).text })
        }
    }

    @Test fun `demo previews match the supplied inline and displayed equations and escape unknown TeX`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        fun MessageBody.equations() = blocks.filterIsInstance<Block.Paragraph>().flatMap { p -> p.spans.mapNotNull { it.math } }
        val stored = demo.messages(Feed.Recent, Position.Latest, 75).messages.single { it.id == 103L }.body.equations()
        val preview = MessageBody(demo.render(demo.source(103))).equations()
        assertEquals(listOf(false, true), stored.map { it.display })
        assertEquals(stored.map { it.markdown }, preview.map { it.markdown })
        assertTrue((stored + preview).all { it.layout != null })
        val unknown = "\\unknown{<a href='https://example.org'>}"
        val fallback = MessageBody(demo.render("```math\n$unknown\n```")).equations().single()
        assertEquals(unknown, fallback.source)
        assertNull(fallback.layout)
        assertTrue(MessageBody(demo.render("`\$\$x\$\$`")).equations().isEmpty())
    }

    @Test fun `demo sources preserve Markdown without generated embeds or HTML in edits and quotes`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        assertTrue(demo.render(demo.source(101)).contains("href=\"/#narrow/channel/20-design/topic/Type.20scale/with/103\""))
        assertEquals(3, Regex("/user_uploads/").findAll(demo.source(103)).count())
        assertEquals("There’s a new place across from the station. [Here’s the menu.](https://example.org/cafe)", demo.source(104))
        assertTrue(demo.source(107).contains("```spoiler Benchmark results"))
        val original = "The build is ready for testing. @*Mobile*"
        assertEquals(original, demo.editSource(106).text)
        demo.change(106, MessageChange.Edit(original, "**Updated** @*Mobile*"))
        assertEquals(listOf(original, "**Updated** @*Mobile*"), demo.revisions(106).map { it.source })
    }

    @Test fun `Mermaid preview preserves the original diagram and treats markup as source`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val stored = demo.messages(Feed.Recent, Position.Latest, 75).messages.single { it.id == 102L }.body
        val code = stored.blocks.filterIsInstance<Block.Code>().single()
        assertEquals("mermaid", code.language)
        assertEquals(demo.source(102).substringAfter("```mermaid\n").substringBefore("\n```"), code.text)
        assertEquals(code, MessageBody(demo.render(demo.source(102))).blocks.last())
        val source = "flowchart LR\nA[\"</script><img src='https://example.org'>\"] --> B"
        assertEquals(Block.Code("mermaid", source), MessageBody(demo.render("```mermaid\n$source\n```")).blocks.single())
    }

    @Test fun `a hundred node Mermaid diagram survives formatting preview and delivery intact`() = runBlocking {
        val source = javaClass.getResource("/rescate-orbital.mmd")!!.readText().trimEnd()
        val markdown = Selection(source, 0, source.length).format(Format.Mermaid).text
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val chat = demo.messages(Feed.Recent, Position.Latest, 75).messages.single { it.id == 113L }.conversation
        val id = demo.send(chat, markdown, java.util.UUID.randomUUID())
        val sent = demo.messages(Feed.Chat(chat), Position.Latest, 75).messages.single { it.id == id }
        for (body in listOf(MessageBody(localMarkdown(markdown)), MessageBody(demo.render(markdown)), sent.body)) {
            val block = body.blocks.single() as Block.Code
            assertTrue(block.showDiagram)
            assertEquals(source, block.text)
        }
    }

    @Test fun `server and local tables keep column alignment in headings and data without changing CSV`() = runBlocking {
        val source = "| Item | Stage | Count | Notes |\n| :--- | :----: | -----: | --- |\n| **North** | Ready | 12 | |\n| South | | 4 | OK |"
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("table-alignment"))
            val table = MessageBody(client.render(source)).blocks.single() as Block.Table
            assertEquals(listOf(TableAlignment.Left, TableAlignment.Center, TableAlignment.Right, TableAlignment.Default), table.alignments)
            assertEquals(table, MessageBody(localMarkdown(source)).blocks.single())
            assertTrue(table.rows.first().all { it.header })
            assertTrue(table.rows[1][0].spans.single().bold)
            val snapshot = table.export { it.text }
            assertEquals(table.alignments, snapshot.alignments)
            assertEquals("\"Item\",\"Stage\",\"Count\",\"Notes\"\r\n\"North\",\"Ready\",\"12\",\"\"\r\n\"South\",\"\",\"4\",\"OK\"\r\n",
                buildString { snapshot.writeCsv(this) })
        }
    }

    @Test fun `demo preserves wide tables in previews, escaped dividers, empty cells and spoiler tables`() = runBlocking {
        val demo = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val sheet = "Region\tBuild\tTime\tNotes\tResult\nR&D\t**2**\t\tA|B\t<ready>"
        val source = Selection(sheet, 0, sheet.length).format(Format.Table).text
        val table = MessageBody(demo.render(source)).blocks.single() as Block.Table
        assertTrue(table.rows[1][1].spans.single().bold)
        assertEquals(listOf("R&D", "2", "", "A|B", "<ready>"), table.export { it.text }.rows.last())
        val hidden = MessageBody(demo.render(demo.source(107))).blocks.filterIsInstance<Block.Spoiler>().single()
        assertEquals(3, (hidden.body.single() as Block.Table).rows.size)
        assertTrue(MessageBody(demo.render("A | B\n--|--\nC | D")).blocks.none { it is Block.Table })
    }

    @Test fun `demo labels code by lexer and preserves whitespace and custom language tags`() {
        val body = MessageBody(localMarkdown("~~~py3\n    a < b\n\n~~~\n```my-lang\n<&>\n```"))
        assertEquals(listOf(Block.Code("Python", "    a < b\n"), Block.Code("my-lang", "<&>")), body.blocks)
    }

    @Test fun `demo renders nested lists and lets the first item determine numbering`() {
        val body = MessageBody(localMarkdown("17. One\n  - **A**\n  + B\n  * C\n1. Two\nDone"))
        assertEquals("One A B C Two Done", body.preview)
        val items = body.blocks.filterIsInstance<Block.Item>()
        assertEquals(listOf("17.", "18."), items.map { it.marker })
        val nested = items.first().body.filterIsInstance<Block.Item>()
        assertEquals(listOf("•", "•", "•"), nested.map { it.marker })
        assertTrue((nested.first().body.first() as Block.Paragraph).spans.first().bold)
    }

    @Test fun `demo previews escape HTML and keep formatted spoiler text out of summaries`() {
        val body = MessageBody(localMarkdown("**Hello** <time:2027-01-15T18:00:00+01:00>\n```spoiler Details\n*Secret*\n```\n`**plain**` <div>"))
        assertTrue((body.blocks.first() as Block.Paragraph).spans.first().bold)
        assertNotNull((body.blocks.first() as Block.Paragraph).spans.last().time)
        assertTrue(body.preview.endsWith("Details **plain** <div>"))
        assertFalse(body.preview.contains("Secret"))
    }

    @Test fun `bot transmission in Type scale is a downloadable animated SVG outside my uploads`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val topic = Conversation.Thread(Channel(20, "design"), "Type scale")
        val row = client.messages(Feed.Chat(topic)).messages.single { it.sender.id == 7L }
        val link = row.body.blocks.filterIsInstance<Block.Paragraph>().single().spans.single().href!!
        val file = requireNotNull(uploadLink(link, client.organization))
        assertEquals(file.markdown(), client.source(row.id))
        assertFalse(client.files().files.any { it.attachment == file })
        val preview = requireNotNull(Downloads(client, this).svgPreviews.image(file.url))
        assertEquals(2f, preview.ratio, 0f)
        assertNotNull(preview.animation)
        val bytes = java.io.ByteArrayOutputStream()
        client.download(file.url, bytes) { _, _ -> }
        assertArrayEquals(javaClass.getResource("/demo/transmission.svg")!!.readBytes(), bytes.toByteArray())
    }

    @Test fun `demo links preserve filename and bytes until the upload is deleted`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val file = client.upload(Upload("Notes + text.txt", "text/plain", null) { "Sample".byteInputStream() })
        assertTrue(client.render(file.markdown()).contains("href=\"${file.url}\""))
        assertEquals(file, uploadLink(file.url, client.organization))
        val bytes = java.io.ByteArrayOutputStream()
        client.download(file.url, bytes) { _, _ -> }
        assertEquals("Sample", bytes.toString("UTF-8"))
        val files = client.files().files
        assertEquals(listOf(103L), files.single { it.attachment.name == "inter.png" }.uses)
        client.removeFile(files.single { it.attachment == file }.id)
        val failure = runCatching { client.download(file.url, bytes) { _, _ -> } }.exceptionOrNull()
        assertTrue(failure is ChatFailure)
    }

    @Test fun `legacy uploads retain full message references and normalize fractional milliseconds`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("attachments-legacy"))
            val snapshot = client.files()
            assertEquals(6049L, snapshot.organizationBytes)
            assertEquals(listOf(1767078900L, 1767078100L), snapshot.files.map { it.created })
            assertEquals(listOf(113L, 109L), snapshot.files.first().uses)
            assertTrue(snapshot.files.last().uses.isEmpty())
            server.reply(fixture("attachments").replace("\"message_ids\"", "\"unknown\""))
            assertEquals(Problem.Server, (runCatching { client.files() }.exceptionOrNull() as ChatFailure).problem)
        }
    }

    @Test fun `registered file limit rejects a known oversize document before opening it or sending a request`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("preferences-queue"))
            server.reply("{}")
            val initial = withTimeout(5_000) { client.changes().take(1).toList().single() }
            assertTrue(Change.UploadLimit(25) in initial)
            val count = server.requestCount
            val large = Upload("report", null, 25L * 1024 * 1024 + 1) { error("do not open") }
            assertEquals(Problem.UploadSize, (runCatching { client.upload(large) }.exceptionOrNull() as ChatFailure).problem)
            assertEquals(count, server.requestCount)
        }
    }

    @Test fun `bounded multipart bodies reject missing changed and oversized streams without writing extra bytes`() {
        val sink = okio.Buffer()
        fun stream(size: Long?, content: String) = StreamBody(Upload("report", null, size) { content.byteInputStream() }, 5)
        stream(null, "12345").writeTo(sink)
        assertEquals("12345", sink.readUtf8())
        val tooLarge = assertThrows(UploadException::class.java) { stream(null, "123456").writeTo(sink) }
        assertEquals(Problem.UploadSize, tooLarge.problem)
        assertEquals(0L, sink.size)
        for (size in listOf(2L, 4L)) {
            val changed = assertThrows(UploadException::class.java) { stream(size, "123").writeTo(sink) }
            assertEquals(Problem.UploadAccess, changed.problem)
        }
        val expired = Upload("expired", null, null) { throw SecurityException() }
        assertEquals(Problem.UploadAccess, assertThrows(UploadException::class.java) { StreamBody(expired).writeTo(sink) }.problem)
    }

    @Test fun `file upload streams one part and safely inserts the server filename`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("upload"))
            val upload = client.upload(Upload("notes.txt", "text/plain", null) { "demo notes".byteInputStream() })
            val request = server.takeRequest()
            assertEquals("/api/v1/user_uploads", request.url.encodedPath)
            assertTrue(request.headers["Content-Type"]!!.startsWith("multipart/form-data;"))
            val body = request.body!!.utf8()
            assertTrue(body.contains("name=\"filename\"; filename=\"notes.txt\""))
            assertTrue(body.contains("demo notes"))
            assertEquals("[Review notes.txt](/user_uploads/1/ab/example/notes.txt)", upload.markdown())
            server.reply(fixture("attachments"))
            val files = client.files().files
            assertEquals(listOf(1767078900L, 1767078100L), files.map { it.created })
            assertEquals(listOf(109L), files.first().uses)
            assertEquals("/api/v1/attachments", server.takeRequest().url.encodedPath)
            server.reply("""{"result":"success"}""")
            client.removeFile(8)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/attachments/8", delete.url.encodedPath)
        }
    }

    @Test fun `preview renders Markdown without posting a message`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("rendered"))
            assertEquals("<p><strong>Hello</strong></p>", client.render("**Hello**"))
            assertEquals("/api/v1/messages/render", server.takeRequest().url.encodedPath)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun `composer draft snapshots require complete unique ids without fetching directories and events invalidate the snapshot`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val body = fixture("composer-drafts")
            server.reply(body)
            val snapshot = client.draftSnapshot()
            assertEquals(listOf("channel:20:", "dm:4,5", "dm:1"), snapshot.map { it.to?.key })
            assertEquals("/api/v1/drafts", server.takeRequest().url.encodedPath)
            for (bad in listOf(body.replace("\"count\":3", "\"count\":4"), body.replace("\"id\":32", "\"id\":31"))) {
                server.reply(bad)
                assertTrue(runCatching { client.draftSnapshot() }.isFailure)
                assertEquals("GET", server.takeRequest().method)
            }
            server.reply(fixture("queue")); server.reply(fixture("composer-draft-events")); server.reply("{}")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            assertEquals(setOf(Change.Saved(CollectionKind.Drafts)), changes.last())
        }
    }

    @Test fun `draft creation batches an array but replacement preserves the audience in one object`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            listOf("drafts", "subscriptions", "members").forEach { server.reply(fixture(it)) }
            val drafts = client.saved(CollectionKind.Drafts).filterIsInstance<SavedText.Draft>()
            assertEquals(listOf("channel:20:inbox layout", "dm:4,5", null), drafts.map { it.to?.key })
            assertEquals("/api/v1/drafts", server.takeRequest().url.encodedPath)
            repeat(2) { server.takeRequest() }
            server.reply(fixture("draft-created"))
            assertEquals(13L, client.save(drafts.first().copy(id = null)))
            val create = java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8")
            assertEquals("""drafts=[{"type":"stream","to":[20],"topic":"Inbox layout","content":"Notes","timestamp":1767078900}]""", create)
            server.reply("""{"result":"success"}""")
            client.save(drafts[1].copy(text = "A & B"))
            val update = server.takeRequest()
            assertEquals("PATCH", update.method)
            assertEquals("/api/v1/drafts/11", update.url.encodedPath)
            assertEquals("""draft={"type":"private","to":[4,5],"topic":"","content":"A & B","timestamp":1767078800}""",
                java.net.URLDecoder.decode(update.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success"}""")
            client.delete(CollectionKind.Drafts, 11)
            assertEquals("DELETE", server.takeRequest().method)
        }
    }

    @Test fun `changing server draft destinations patches one original id and clears obsolete audience fields`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("composer-drafts"))
            val (channel, group) = client.draftSnapshot()
            assertEquals("GET", server.takeRequest().method)
            suspend fun change(draft: SavedText.Draft, expected: String) {
                server.reply("""{"result":"success"}""")
                assertEquals(draft.id, client.save(draft))
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/drafts/${draft.id}", request.url.encodedPath)
                assertEquals(expected, java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8"))
            }
            val thread = channel.to as Conversation.Thread
            change(channel.copy(to = group.to),
                """draft={"type":"private","to":[4,5],"topic":"","content":"General","timestamp":1767078900}""")
            change(group.copy(to = thread.copy(topic = "Exact & Mixed")),
                """draft={"type":"stream","to":[20],"topic":"Exact & Mixed","content":"Small group","timestamp":1767078899}""")
        }
    }

    private suspend fun MockWebServer.registerLevel(client: ChatClient, level: Int): Change.Preferences {
        reply(fixture("preferences-queue").replace("\"zulip_feature_level\":530", "\"zulip_feature_level\":$level"))
        reply("{}")
        val changes = withTimeout(5_000) { client.changes().take(1).toList().single() }
        assertEquals("/api/v1/register", takeRequest().url.encodedPath)
        assertEquals("DELETE", takeRequest().method)
        return changes.filterIsInstance<Change.Preferences>().single()
    }

    @Test fun `earlier servers support only a subset of snippet and reminder operations`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val snippet = SavedText.Snippet(4, "abc", "Welcome")
            val reminder = Delivery(DeliveryTarget.Reminder(109), "", 3165826990L)
            suspend fun denied(block: suspend () -> Unit) {
                val count = server.requestCount
                assertEquals(Problem.Forbidden, (runCatching { block() }.exceptionOrNull() as? ChatFailure)?.problem)
                assertEquals(count, server.requestCount)
            }
            server.registerLevel(client, 296)
            denied { client.saved(CollectionKind.Snippets) }
            denied { client.save(snippet.copy(id = null)) }
            denied { client.delete(CollectionKind.Snippets, 4) }
            server.registerLevel(client, 297)
            server.reply(fixture("snippet-created"))
            assertEquals(8L, client.save(snippet.copy(id = null)))
            assertEquals("POST", server.takeRequest().method)
            denied { client.save(snippet) }
            denied { client.schedule(reminder) }
            server.registerLevel(client, 381)
            server.reply(fixture("reminder-created"))
            assertEquals(ScheduleReceipt(42), client.schedule(reminder))
            assertEquals("scheduled_delivery_timestamp=3165826990&message_id=109", server.takeRequest().body!!.utf8())
            denied { client.pending(ScheduleKind.Reminders) }
            denied { client.unschedule(ScheduleKind.Reminders, 42) }
            server.registerLevel(client, 399)
            server.reply(fixture("reminders"))
            assertEquals(42L, client.pending(ScheduleKind.Reminders).single().id)
            server.takeRequest()
            denied { client.schedule(reminder.copy(content = "note")) }
            assertEquals(200, server.registerLevel(client, 415).noteLimit)
            denied { client.schedule(reminder.copy(content = "📅".repeat(201))) }
            denied { client.schedule(reminder.copy(id = 42L)) }
            server.reply(fixture("reminder-note-ignored"))
            assertEquals(ScheduleReceipt(42, true), client.schedule(reminder.copy(content = "📅".repeat(200))))
            server.takeRequest()
            server.reply("""{"result":"success","ignored_parameters_unsupported":["title"]}""")
            assertEquals(Problem.Server, (runCatching { client.save(snippet) }.exceptionOrNull() as? ChatFailure)?.problem)
        }
    }

    @Test fun `snippets keep Markdown and use the returned ID for edits and deletion`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 368)
            server.reply(fixture("snippets"))
            val snippet = client.saved(CollectionKind.Snippets).single() as SavedText.Snippet
            assertEquals("Hello **team**", snippet.text)
            assertEquals("/api/v1/saved_snippets", server.takeRequest().url.encodedPath)
            server.reply(fixture("snippet-created"))
            val id = client.save(snippet.copy(id = null))
            assertEquals(8L, id)
            assertEquals("POST", server.takeRequest().method)
            server.reply("""{"result":"success"}""")
            client.save(snippet.copy(id = id, title = "New & old", text = "!"))
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals("title=New+%26+old&content=%21", patch.body!!.utf8())
            server.reply("""{"result":"success"}""")
            client.delete(CollectionKind.Snippets, id)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/saved_snippets/8", delete.url.encodedPath)
        }
    }

    @Test fun `schedule distinguishes numeric channel IDs from group arrays and handles failed deliveries`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            listOf("scheduled", "subscriptions", "members").forEach { server.reply(fixture(it)) }
            val pending = client.pending(ScheduleKind.Messages)
            assertEquals("/api/v1/scheduled_messages", server.takeRequest().url.encodedPath)
            repeat(2) { server.takeRequest() }
            assertTrue(pending.first().failed)
            server.reply("""{"result":"success"}""")
            client.schedule(pending.first().copy(at = 3165826990L))
            val update = server.takeRequest()
            assertEquals("PATCH", update.method)
            assertEquals("/api/v1/scheduled_messages/7", update.url.encodedPath)
            assertEquals("scheduled_delivery_timestamp=3165826990&type=channel&to=20&topic=Inbox+layout&content=Notes", update.body!!.utf8())
            server.reply(fixture("scheduled-created"))
            val id = client.schedule(pending.last().copy(id = null)).id
            assertEquals(9L, id)
            val create = server.takeRequest()
            assertEquals("POST", create.method)
            val body = create.body!!.utf8()
            assertTrue(body.contains("type=direct&to=%5B4%2C5%5D"))
            assertTrue(body.endsWith("&read_by_sender=true"))
            server.reply("""{"result":"success"}""")
            client.unschedule(ScheduleKind.Messages, id)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/scheduled_messages/9", delete.url.encodedPath)
        }
    }

    @Test fun `destination PATCH uses existing schedule ID and omits unchanged text and time`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            listOf("scheduled", "subscriptions", "members").forEach { server.reply(fixture(it)) }
            val (failed, group) = client.pending(ScheduleKind.Messages)
            repeat(3) { server.takeRequest() }
            val channel = Channel(10, "general")
            val thread = DeliveryTarget.Message(Conversation.Thread(channel, "New topic"))
            val toChannel = group.copy(target = thread)
            suspend fun patch(from: Delivery, to: Delivery): String {
                server.reply("""{"result":"success","msg":""}""")
                client.changeDestination(from, to)
                val request = server.takeRequest()
                assertEquals("PATCH", request.method)
                assertEquals("/api/v1/scheduled_messages/${from.id}", request.url.encodedPath)
                return request.body!!.utf8()
            }
            server.registerLevel(client, 183)
            val before = server.requestCount
            assertEquals(Problem.Forbidden, (runCatching { client.changeDestination(group, toChannel) }.exceptionOrNull() as? ChatFailure)?.problem)
            assertEquals(before, server.requestCount)
            server.registerLevel(client, 184)
            assertEquals("type=stream&to=10&topic=New+topic", patch(group, toChannel))
            server.registerLevel(client, 248)
            assertEquals("type=channel&to=10&topic=New+topic", patch(group, toChannel))
            assertEquals("type=direct&to=%5B4%2C5%5D", patch(toChannel, group))
            val self = DeliveryTarget.Message(Conversation.Direct.of(listOf(client.me), client.me))
            assertEquals("type=direct&to=%5B1%5D", patch(group, group.copy(target = self)))
            assertEquals("type=direct&to=%5B4%2C5%5D&content=New+text&scheduled_delivery_timestamp=3165826990",
                patch(failed, failed.copy(target = group.target, content = "New text", at = group.at)))
            server.registerLevel(client, 334)
            val general = toChannel.copy(target = DeliveryTarget.Message(Conversation.Thread(channel, "")))
            assertEquals("type=channel&to=10&topic=", patch(toChannel, general))
            server.reply("""{"result":"success","ignored_parameters_unsupported":["to"]}""")
            assertEquals(Problem.Server, (runCatching { client.changeDestination(group, toChannel) }.exceptionOrNull() as? ChatFailure)?.problem)
            assertEquals("PATCH", server.takeRequest().method)
        }
    }

    @Test fun `demo destination changes deliver only once to the new topic`() = runBlocking {
        var clock = 100L
        val demo = DemoClient({ fixture(it.removeSuffix(".json")) }) { clock }
        val channel = demo.subscriptions().first { it.channel.id == 20L }.channel
        val before = Conversation.Thread(channel, "Inbox layout")
        val after = Conversation.Thread(channel, "Type scale")
        val text = "**Scheduled** for a different topic"
        val id = demo.schedule(Delivery(DeliveryTarget.Message(before), text, 102)).id
        val original = demo.pending(ScheduleKind.Messages).single()
        val edited = original.copy(target = DeliveryTarget.Message(after))
        demo.changeDestination(original, edited)
        assertEquals(edited.copy(id = id), demo.pending(ScheduleKind.Messages).single())
        clock = 103
        assertTrue(demo.pending(ScheduleKind.Messages).isEmpty())
        assertTrue(demo.messages(Feed.Chat(before)).messages.none { it.html.contains("for a different topic") })
        assertEquals(1, demo.messages(Feed.Chat(after)).messages.count { it.html.contains("for a different topic") })
    }

    @Test fun `only scheduled self DMs and reminders arrive unread to the author`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val self = Conversation.Direct.of(listOf(client.me), client.me)
            server.reply("""{"id":114}""")
            client.send(self, "now")
            assertTrue(server.takeRequest().body!!.utf8().endsWith("&read_by_sender=true"))
            server.reply(fixture("scheduled-created"))
            client.schedule(Delivery(DeliveryTarget.Message(self), "later", 3165826990L))
            assertTrue(server.takeRequest().body!!.utf8().endsWith("&read_by_sender=false"))
        }
        var clock = 100L
        val demo = DemoClient({ fixture(it.removeSuffix(".json")) }) { clock }
        val self = Conversation.Direct.of(listOf(demo.me), demo.me)
        val id = demo.send(self, "now")
        demo.schedule(Delivery(DeliveryTarget.Message(self), "later", 101))
        demo.schedule(Delivery(DeliveryTarget.Reminder(id), "review", 102))
        clock = 103
        assertEquals(listOf(false, true, true), demo.messages(Feed.Chat(self)).messages.filter { it.id >= id }.map { it.unread })
    }

    @Test fun `a reminder references the original message but cancellation uses the reminder ID`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 415)
            server.reply(fixture("reminder-created"))
            val reminder = Delivery(DeliveryTarget.Reminder(109), "Review", 3165826990L)
            val id = client.schedule(reminder).id
            val create = server.takeRequest()
            assertEquals("/api/v1/reminders", create.url.encodedPath)
            assertEquals("scheduled_delivery_timestamp=3165826990&message_id=109&note=Review", create.body!!.utf8())
            server.reply(fixture("reminders"))
            val listed = client.pending(ScheduleKind.Reminders).single()
            assertEquals(reminder.copy(id = id, rendered = "<p>Review</p>"), listed)
            assertEquals("Review", listed.summary)
            server.takeRequest()
            server.reply("""{"result":"success"}""")
            client.unschedule(ScheduleKind.Reminders, id)
            val delete = server.takeRequest()
            assertEquals("DELETE", delete.method)
            assertEquals("/api/v1/reminders/42", delete.url.encodedPath)
        }
    }

    @Test fun `demo sends only due messages once and honors cancellation`() = runBlocking {
        var clock = 1767079000L
        val client = DemoClient({ fixture(it.removeSuffix(".json")) }) { clock }
        val chat = Conversation.Thread(Channel(20, "design"), "Tomorrow")
        val delivery = Delivery(DeliveryTarget.Message(chat), "Later", clock + 60)
        val id = client.schedule(delivery).id
        client.unschedule(ScheduleKind.Messages, client.schedule(delivery.copy(content = "Cancelled")).id)
        client.schedule(delivery.copy(id = id, at = clock + 90))
        clock += 60
        assertTrue(client.messages(Feed.Chat(chat)).messages.isEmpty())
        clock += 30
        assertEquals("Later", client.messages(Feed.Chat(chat)).messages.single().body.preview)
        assertTrue(client.pending(ScheduleKind.Messages).isEmpty())
        assertEquals(1, client.messages(Feed.Chat(chat)).messages.size)
    }

    @Test fun `topic moves only send changed fields and deletion follows explicit incomplete responses`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(20, "design"), "Inbox layout")
            server.reply("""{"result":"success"}""")
            client.move(Move(109, thread, thread.toggleResolved(), MoveRange.EntireTopic))
            val resolve = server.takeRequest()
            assertEquals("PATCH", resolve.method)
            assertEquals("/api/v1/messages/109", resolve.url.encodedPath)
            assertEquals("topic=✔ Inbox layout&propagate_mode=change_all&send_notification_to_old_thread=false&send_notification_to_new_thread=true",
                java.net.URLDecoder.decode(resolve.body!!.utf8(), "UTF-8"))
            server.reply("""{"result":"success"}""")
            client.move(Move(109, thread, thread.copy(channel = Channel(10, "general")), MoveRange.FromHere, true, false))
            assertEquals("stream_id=10&propagate_mode=change_later&send_notification_to_old_thread=true&send_notification_to_new_thread=false",
                server.takeRequest().body!!.utf8())
            server.reply(fixture("topic-deletion"))
            server.reply("""{"result":"success","complete":true}""")
            client.deleteTopic(thread)
            repeat(2) {
                val batch = server.takeRequest()
                assertEquals("/api/v1/streams/20/delete_topic", batch.url.encodedPath)
                assertEquals("topic_name=Inbox+layout", batch.body!!.utf8())
            }
        }
    }

    @Test fun `move deadline responses preserve a possible start without repeating the request`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(20, "design"), "Inbox layout")
            val move = Move(113, thread, thread.copy(topic = "Review"), MoveRange.EntireTopic)
            for ((body, window) in listOf(fixture("move-deadline") to MoveWindow(111, 2, 3),
                """{"result":"error","code":"MOVE_MESSAGES_TIME_LIMIT_EXCEEDED","first_message_id_allowed_to_move":null}""" to MoveWindow(null))) {
                server.enqueue(MockResponse.Builder().code(400).body(body).build())
                val failure = runCatching { client.move(move) }.exceptionOrNull() as MoveDeadline
                assertEquals(window, failure.window)
                assertTrue(server.takeRequest().body!!.utf8().contains("propagate_mode=change_all"))
            }
            assertEquals(3, server.requestCount)
        }
    }

    @Test fun `moving a suffix keeps unrelated messages and records the topic in edit history`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val source = Conversation.Thread(Channel(20, "design"), "Inbox layout")
        val target = source.copy(topic = "Review")
        client.move(Move(111, source, target, MoveRange.FromHere))
        assertEquals(listOf(108L, 109L), client.messages(Feed.Chat(source)).messages.map { it.id })
        assertEquals(listOf(111L, 113L), client.messages(Feed.Chat(target)).messages.map { it.id })
        assertEquals(listOf("Inbox layout", "Review"), client.revisions(111).map { it.topic })
        assertTrue(client.messages(Feed.Chat(target)).messages.all { it.moved && !it.edited })
        client.deleteTopic(target)
        assertTrue(client.messages(Feed.Chat(target)).messages.isEmpty())
        assertEquals(2, client.messages(Feed.Chat(source)).messages.size)
    }

    @Test fun `registration loads followed topics and the last policy change wins across casing`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.reply(fixture("topic-queue"))
            server.reply(fixture("topic-events"))
            server.reply("""{"result":"success"}""")
            val changes = withTimeout(5_000) { client.changes().take(2).toList() }
            val initial = changes.first().filterIsInstance<Change.Visibility>().single().topics
            assertEquals(listOf(ConfiguredTopic(20, "Inbox layout", TopicVisibility.Followed, 1767078888)), initial)
            val updated = TopicSettings().apply(initial).apply((changes.last().single() as Change.Visibility).topics)
            assertEquals(mapOf("channel:30:" to ConfiguredTopic(30, "", TopicVisibility.Unmuted, 1767078920)), updated.entries)
            assertTrue(server.takeRequest().body!!.utf8().contains("user_topic"))
            repeat(2) { server.takeRequest() }
            server.reply("""{"result":"success"}""")
            client.visibility(Conversation.Thread(Channel(20, "design"), "Inbox layout"), TopicVisibility.Muted)
            val mute = server.takeRequest()
            assertEquals("/api/v1/user_topics", mute.url.encodedPath)
            assertEquals("stream_id=20&topic=Inbox+layout&visibility_policy=1", mute.body!!.utf8())
        }
    }

    @Test fun `topic writes follow legacy mute explicit unmute follow and empty topic feature levels`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(20, "design"), "Actual Case")
            for (level in listOf(169, 170, 219, 334)) {
                server.reply(fixture("queue").trim().dropLast(1) + ""","zulip_feature_level":$level}""")
                server.reply("{}")
                withTimeout(5_000) { client.changes().first() }
                repeat(2) { server.takeRequest() }
                val choices = listOf(TopicVisibility.Muted, TopicVisibility.Default, TopicVisibility.Unmuted, TopicVisibility.Followed)
                for ((i, policy) in choices.withIndex()) {
                    if (level < listOf(134, 134, 170, 219)[i]) {
                        assertTrue(runCatching { client.visibility(thread, policy) }.exceptionOrNull() is ChatFailure)
                        continue
                    }
                    server.reply("""{"result":"success"}""")
                    client.visibility(if (level == 334) thread.copy(topic = "") else thread, policy)
                    val request = server.takeRequest()
                    assertEquals(if (level < 170) "PATCH" else "POST", request.method)
                    assertEquals(if (level < 170) "/api/v1/users/me/subscriptions/muted_topics" else "/api/v1/user_topics", request.url.encodedPath)
                    val field = if (level < 170) "op=${if (i == 0) "add" else "remove"}" else "visibility_policy=${listOf(1, 0, 2, 3)[i]}"
                    assertEquals("stream_id=20&topic=${if (level == 334) "" else "Actual+Case"}&$field", request.body!!.utf8())
                }
            }
        }
    }

    @Test fun `mark unread from here advances over processed IDs even if only some flags changed`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            server.registerLevel(client, 525)
            server.reply(fixture("flag-batch"))
            server.reply("""{"last_processed_id":113,"found_newest":true,"ignored_because_not_subscribed_channels":[20]}""")
            val feed = Feed.Chat(Conversation.Thread(Channel(20, "design"), "Inbox layout"))
            val failure = runCatching { client.markRange(feed, false, 109) }.exceptionOrNull()
            assertEquals(Problem.Unsubscribed, (failure as ChatFailure).problem)
            for ((anchor, include) in listOf(109 to true, 111 to false)) {
                val request = server.takeRequest()
                assertEquals("/api/v1/messages/flags/narrow", request.url.encodedPath)
                val body = java.net.URLDecoder.decode(request.body!!.utf8(), "UTF-8")
                assertTrue(body.startsWith("anchor=$anchor&include_anchor=$include&num_before=0&num_after=1000"))
                assertTrue(body.endsWith("""narrow=[{"operator":"channel","operand":20},{"operator":"topic","operand":"Inbox layout"}]&op=remove&flag=read"""))
            }
        }
    }

    @Test fun `unread ranges preserve structural and keyword filters and reject changing or unsupported scopes`() = runBlocking {
        MockWebServer().use { server ->
            val client = server.login()
            val thread = Conversation.Thread(Channel(20, "design"), "Inbox layout")
            val matches = Feed.Results(Search("sender:2 mockups", thread))
            server.registerLevel(client, 154)
            assertTrue(runCatching { client.markRange(matches, false, 108) }.exceptionOrNull() is ChatFailure)
            server.registerLevel(client, 525)
            val before = server.requestCount
            for (query in listOf("near:108", "with:108", "date:2025-01-01 sender:2")) {
                assertTrue(runCatching { client.markRange(Feed.Results(Search(query)), false, 108) }.exceptionOrNull() is ChatFailure)
            }
            assertEquals(before, server.requestCount)
            server.reply("""{"last_processed_id":113,"found_newest":true}""")
            client.markRange(matches, false, 108)
            val body = java.net.URLDecoder.decode(server.takeRequest().body!!.utf8(), "UTF-8")
            assertTrue(body.startsWith("anchor=108&include_anchor=true&num_before=0&num_after=1000"))
            assertTrue(body.endsWith("""narrow=[{"operator":"channel","operand":20},{"operator":"topic","operand":"Inbox layout"},{"operator":"sender","operand":2},{"operator":"search","operand":"mockups"}]&op=remove&flag=read"""))
        }
    }

    @Test fun `topic status reads preserve DMs and followed exceptions inside muted channels`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val design = client.subscriptions().single { it.channel.id == 20L }
        client.updateOptions(design, design.options.copy(muted = true))
        val followed = Conversation.Thread(design.channel, "Inbox layout")
        client.visibility(followed, TopicVisibility.Followed)
        val planning = Conversation.Thread(Channel(10, "general"), "Weekly planning")
        client.visibility(planning, TopicVisibility.Muted)
        val muted = Feed.Results(TopicRead.Muted.query)
        val unfollowed = Feed.Results(TopicRead.Unfollowed.query)
        val unread = Feed.Results(Search("is:unread"))
        suspend fun ids(feed: Feed) = client.messages(feed).messages.map { it.id }
        assertEquals(listOf(110L), ids(muted))
        assertEquals(listOf(110L), ids(unfollowed))
        client.markRange(muted, true)
        assertEquals(listOf(111L, 112L, 113L), ids(unread))
        client.visibility(followed, TopicVisibility.Unmuted)
        assertTrue(ids(muted).isEmpty())
        assertEquals(listOf(111L, 113L), ids(unfollowed))
        client.markRange(unfollowed, true)
        assertEquals(listOf(112L), ids(unread))
    }

    @Test fun `marking all direct messages read leaves channel mentions and topic counts intact`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        client.markRange(Feed.Directs, true)
        val rows = client.messages(Feed.Results(Search("is:unread"))).messages
        assertEquals(listOf(110L, 111L, 113L), rows.map { it.id })
        assertTrue(rows.first().mentioned)
    }

    @Test fun `a channel read does not clear unrelated conversations`() = runBlocking {
        val client = DemoClient(load = { fixture(it.removeSuffix(".json")) })
        val channel = Channel(20, "design")
        client.markRange(Feed.ChannelHistory(channel), true)
        val unread = Feed.Results(Search("is:unread"))
        val other = client.messages(unread).messages.map { it.id }
        assertTrue(110L in other && 113L !in other)
        client.markRange(Feed.Chat(Conversation.Thread(channel, "Inbox layout")), false, 111)
        assertEquals(listOf(111L, 113L), client.messages(unread).messages.map { it.id }.filterNot { it in other })
    }
}
