package chat.rill.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BackgroundAlertsTest {
    @Test fun `notification links keep the verified origin and direct message audience`() {
        val account = WorkspaceId("https://chat.example.org", 1)
        val link = ExternalConversation.alert(account, AlertTarget(34, setOf(1, 3)))
        assertTrue(link.matches(account))
        assertFalse(link.matches(account.copy(origin = "https://other.example.org")))
        assertFalse(link.matches(account.copy(userId = 2)))
        assertFalse(link.matches(account.copy(userId = 3)))
        assertFalse(ExternalConversation.alert(account, AlertTarget(34, null)).matches(account.copy(userId = 2)))
    }

    @Test fun `a read or dismissed target never returns when old messages become unread`() {
        val direct = AlertTarget(34, setOf(1, 3))
        val previous = AlertCursor(38, direct)
        val changed = direct.copy(participants = setOf(1, 4))
        val cleared = previous.advance(35, listOf(changed))
        assertEquals(AlertCursor(38), cleared)
        assertEquals(cleared, cleared.advance(36, listOf(direct)))
        assertEquals(AlertCursor(42, AlertTarget(41, null)), previous.advance(42,
            listOf(AlertTarget(41, null), direct, AlertTarget(40, null))))
    }

    @Test fun `a failed check preserves opt in and the last successful time until disabled`() = runTest {
        val actions = mutableListOf<AlertAction>()
        val alerts = BackgroundAlerts(this) {
            actions += it
            delay(10)
            when (it) {
                AlertAction.Enable -> 123L
                AlertAction.Check -> throw ChatFailure(Problem.Network)
                else -> null
            }
        }
        alerts.run(AlertAction.Check)
        alerts.run(AlertAction.Enable)
        alerts.run(AlertAction.Enable)
        advanceUntilIdle()
        assertEquals(123L, alerts.state.value.checked)
        alerts.run(AlertAction.Enable)
        alerts.run(AlertAction.Check)
        advanceUntilIdle()
        assertEquals(AlertSettings(123L, problem = Problem.Network), alerts.state.value)
        alerts.run(AlertAction.Disable)
        advanceUntilIdle()
        assertEquals(AlertSettings(), alerts.state.value)
        assertEquals(listOf(AlertAction.Enable, AlertAction.Check, AlertAction.Disable), actions)
    }
}
