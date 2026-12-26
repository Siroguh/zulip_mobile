package chat.zurill.core

import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CloudConversionTest {
    private val workspace = WorkspaceId("https://fairly-quiet-meadow.zulipchat.com", 7)
    private val org = TemporaryOrganization(workspace, UUID.randomUUID(), "Quiet Meadow", 530, 2,
        1802592000L, 1800000000L, UUID.randomUUID())
    private val expiry = CloudExpiry(org, 5000)

    private inner class Server : CloudConversionClient {
        var current: CloudExpiry? = expiry
        var email: String? = "alex@example.org"
        var available = true
        var checked = 0
        var writes = 0
        var verify: suspend () -> Unit = {}
        var write: suspend () -> Unit = {}
        override suspend fun cloudExpiry() = current.also { verify() }
        override suspend fun cloudOwner(org: TemporaryOrganization) = email
        override suspend fun subdomainAvailable(org: TemporaryOrganization, label: String): Boolean {
            checked++
            return available
        }
        override suspend fun makePermanent(org: TemporaryOrganization, label: String) {
            assertEquals(this@CloudConversionTest.org, org)
            assertEquals("meadow-lab", label)
            writes++
            write()
        }
    }

    private fun TestScope.editor(server: Server) = CloudConversion(server, workspace, backgroundScope) { testScheduler.currentTime }
    private fun TestScope.review(editor: CloudConversion): ConversionPanel {
        editor.apply(setOf(Change.Registered, expiry))
        runCurrent()
        editor.open(requireNotNull(editor.warning.value))
        editor.edit("meadow-lab")
        editor.review(requireNotNull(editor.panel.value))
        runCurrent()
        return requireNotNull(editor.panel.value).also { assertEquals(ConversionStage.Review, it.stage) }
    }

    @Test fun `warnings survive missing owner privileges but only current verified owners get conversion`() = runTest {
        val server = Server()
        val editor = editor(server)
        for (email in listOf(null, "", "bad")) {
            server.email = email
            editor.apply(setOf(Change.Registered, expiry))
            runCurrent()
            val warning = requireNotNull(editor.warning.value)
            assertEquals(email == "", warning.needsEmail)
            assertFalse(warning.owner)
            editor.open(warning)
            assertNull(editor.panel.value)
        }
        server.email = "alex@example.org"
        editor.apply(setOf(Change.Registered, expiry.copy(organization = org.copy(level = 103))))
        runCurrent()
        assertFalse(requireNotNull(editor.warning.value).owner)
        editor.apply(setOf(Change.Registered, expiry.copy(organization = org.copy(workspace = workspace.copy(userId = 8)))))
        assertNull(editor.warning.value)
        editor.apply(setOf(Change.Registered, expiry))
        runCurrent()
        val warning = requireNotNull(editor.warning.value)
        assertTrue(warning.owner)
        editor.apply(setOf(Change.Registered))
        editor.open(warning)
        assertNull(editor.warning.value)
        assertNull(editor.panel.value)
    }

    @Test fun `only a different valid subdomain can be reviewed and a lost address returns to editing`() = runTest {
        for (input in listOf("ab", "-abc", "abc-", "Aaa", "abc.foo", "xn--name", "a".repeat(41), "abc/def", "fairly-quiet-meadow"))
            assertNull(org.destination(input))
        assertEquals("https://meadow-lab.zulipchat.com", org.destination("meadow-lab"))
        val server = Server()
        val editor = editor(server)
        val panel = review(editor)
        server.available = false
        editor.convert(panel)
        runCurrent()
        assertTrue(requireNotNull(editor.panel.value).unavailable)
        assertEquals(2, server.checked)
        editor.convert(panel)
        runCurrent()
        assertEquals(0, server.writes)
    }

    @Test fun `deadline sign in organization authority and owner email must still match after review`() = runTest {
        for (changed in listOf(null, org.copy(plan = 1), org.copy(level = 103), org.copy(created = 1L), org.copy(uuid = UUID.randomUUID()),
            org.copy(deadline = org.deadline + 1), org.copy(name = "Other"), org.copy(signIn = UUID.randomUUID()),
            org.copy(workspace = workspace.copy(origin = "https://other.zulipchat.com")), org.copy(workspace = workspace.copy(userId = 8)))) {
            val server = Server()
            val editor = editor(server)
            val panel = review(editor)
            server.current = changed?.let { expiry.copy(organization = it) }
            editor.convert(panel)
            runCurrent()
            assertEquals(ConversionStage.Changed, editor.panel.value?.stage)
            assertEquals(0, server.writes)
        }
        for (email in listOf(null, "", "other@example.org", "alex@example.org")) {
            val server = Server()
            val editor = editor(server)
            val panel = review(editor)
            server.email = email
            if (email == "alex@example.org") server.current = expiry.copy(expiresAtMillis = 0)
            editor.convert(panel)
            runCurrent()
            assertEquals(0, server.writes)
        }
    }

    @Test fun `live invalidation or expiration during preflight cancels the write`() = runTest {
        for (change in listOf(Change.AccountChanged, Change.OrganizationProfileChanged, CloudExpiryChanged,
            Change.Registered, Change.Disconnected, Change.AccessDenied)) {
            val server = Server()
            val editor = editor(server)
            val panel = review(editor)
            server.verify = { delay(10) }
            editor.convert(panel)
            runCurrent()
            editor.apply(setOf(change))
            advanceTimeBy(11)
            assertNull(editor.panel.value)
            assertEquals(0, server.writes)
        }
        val server = Server()
        val editor = editor(server)
        val panel = review(editor)
        server.verify = { delay(6000) }
        editor.convert(panel)
        advanceTimeBy(6001)
        assertTrue(requireNotNull(editor.warning.value).expired)
        assertNull(editor.panel.value)
        assertEquals(0, server.writes)
    }

    @Test fun `conversion may invalidate the queue before the response and never replays`() = runTest {
        for (lost in listOf(true, false)) {
            val server = Server()
            val editor = editor(server)
            val panel = review(editor)
            server.write = {
                editor.apply(setOf(Change.AccessDenied, Change.Disconnected))
                if (lost) throw ChatFailure(Problem.Network)
            }
            editor.convert(panel)
            editor.convert(panel)
            runCurrent()
            assertEquals(if (lost) ConversionStage.Unconfirmed else ConversionStage.Done, editor.panel.value?.stage)
            assertEquals(1, server.writes)
            assertEquals(2, server.checked)
        }
    }
}
