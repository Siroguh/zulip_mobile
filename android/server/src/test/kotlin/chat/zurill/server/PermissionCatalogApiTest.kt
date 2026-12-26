package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.net.URLDecoder

class PermissionCatalogApiTest {
    private fun fixture(name: String) = javaClass.getResource("/$name")!!.readText()

    @Test fun `one registration covers visible active channels groups realm and actor and always releases the queue`() = runBlocking {
        MockWebServer().use { server ->
            fun reply(text: String) = server.enqueue(MockResponse.Builder().body(text).build())
            server.start()
            reply(fixture("profile.json"))
            val client = Zulip().connect(Account.create("office.example.org/", "alex@example.org", "test-key"), server.url("/").toString().dropLast(1))
            server.takeRequest()
            val data = fixture("permission-catalog.json")
            reply(data); reply("{}")
            val catalog = client.permissionCatalog()
            val register = server.takeRequest()
            assertEquals("/api/v1/register", register.url.encodedPath)
            val form = URLDecoder.decode(register.body!!.utf8(), Charsets.UTF_8)
            assertTrue(form.contains("""fetch_event_types=["realm","realm_user","realm_user_groups","subscription"]"""))
            assertTrue(form.contains("include_subscribers=false"))
            assertEquals("DELETE", server.takeRequest().method)
            assertEquals(UserRole.Owner, catalog.users.single { it.person.id == 1L }.role)
            assertEquals(GroupPermission(setOf(2), setOf(11, 12)), catalog.organization.values[OrganizationRule.Emoji])
            assertEquals(setOf(11L), catalog.joined)
            assertEquals(listOf(11L, 20L, 40L), catalog.channels.map { it.channel.id })
            assertEquals(GroupPermission(setOf(2), setOf(12)), catalog.channels.first().post)
            assertEquals(setOf(12L), catalog.groups.single { it.id == 11L }.permissions.join?.groups)
            assertEquals(setOf(ChannelRule.Post), catalog.settings.channelRules.keys)
            assertEquals(setOf(GroupRule.Join), catalog.settings.rules.keys)
            for (bad in listOf(data.replace("\"direct_subgroups\":[12]", "\"direct_subgroups\":[12,\"13\"]"),
                data.replace("\"members\":[1]", "\"members\":[\"1\"]"), data.replace("\"user_id\":1,", "\"user_id\":3,"),
                data.replace("\"zulip_feature_level\":530", "\"zulip_feature_level\":325"))) {
                reply(bad); reply("{}")
                assertTrue(runCatching { client.permissionCatalog() }.exceptionOrNull() is ChatFailure)
                assertEquals("POST", server.takeRequest().method)
                assertEquals("DELETE", server.takeRequest().method)
            }
        }
    }

    @Test fun `demo removes one reviewed grant per scope and reconciles lost responses without retrying`() = runBlocking {
        val demo = DemoClient(::fixture)
        var channelWrites = 0
        var loseRead = false
        val client = object : ChatClient by demo {
            override suspend fun editChannel(original: ChannelInfo, updated: ChannelInfo) {
                channelWrites++
                demo.editChannel(original, updated)
                throw ChatFailure(Problem.Network)
            }
            override suspend fun permissionCatalog(): PermissionCatalog {
                if (loseRead) throw ChatFailure(Problem.Network)
                return demo.permissionCatalog()
            }
            override suspend fun saveGroup(edit: GroupEdit): Long {
                val id = demo.saveGroup(edit)
                loseRead = true
                return id
            }
        }
        val scope = CoroutineScope(coroutineContext + Job(coroutineContext.job))
        try {
            val groups = WorkspaceStore(client, scope).groups
            groups.open(12)
            val state = withTimeout(5_000) { groups.state.first { !it.loading } }
            groups.reviewPermissions(requireNotNull(state.selected))
            val store = groups.assignments
            suspend fun ready() = withTimeout(5_000) { requireNotNull(store.state.first { it?.busy == false }) }
            fun AssignmentPanel.row(target: PermissionTarget) = requireNotNull(review).assignments.single { it.target == target }
            val channel = PermissionTarget.Stream(Channel(50, "random"), ChannelRule.Post)
            val organization = PermissionTarget.Organization(OrganizationRule.IncomingBots)
            val group = PermissionTarget.Group(11, "Design team", GroupRule.Join)
            val before = ready()
            val original = demo.channelInfo(50)
            val changed = original.copy(post = GroupPermission(setOf(2, 3), setOf(12)))
            demo.editChannel(original, changed)
            store.remove(before, before.row(channel))
            val latest = ready()
            assertTrue(latest.changed)
            store.remove(before, before.row(channel))
            assertEquals(0, channelWrites)
            store.remove(latest, latest.row(channel))
            store.remove(latest, latest.row(channel))
            val result = ready()
            assertEquals(channel, result.removed)
            assertEquals(1, channelWrites)
            assertEquals(changed.copy(post = GroupPermission(setOf(2, 3), emptySet())), demo.channelInfo(50))
            store.remove(result, result.row(organization))
            val next = ready()
            assertEquals(organization, next.removed)
            assertEquals(setOf(8L), demo.permissionCatalog().organization.values.getValue(OrganizationRule.IncomingBots).groups)
            val target = demo.groups().single { it.id == group.id }
            store.remove(next, next.row(group))
            assertTrue(ready().unconfirmed)
            loseRead = false
            store.refresh()
            assertFalse(requireNotNull(ready().review).assignments.any { it.target == group })
            assertEquals(target.withPermission(GroupRule.Join, GroupPermission(emptySet(), setOf(8))), demo.groups().single { it.id == group.id })
        } finally { scope.cancel() }
    }
}
