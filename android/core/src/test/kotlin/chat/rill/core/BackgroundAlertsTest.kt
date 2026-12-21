package chat.rill.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BackgroundAlertsTest {
    @Test fun `pausing updates immediately and restores the previous mode on a failed device write`() = runTest {
        var stored = false
        val writes = mutableListOf<Boolean>()
        val pause = AlertPause(this, { stored }) {
            writes += it
            delay(10)
            if (writes.size == 2) error("storage")
            stored = it
        }
        assertFalse(pause.state.value.canCheck)
        runCurrent()
        assertTrue(pause.state.value.canCheck)
        pause.set(true)
        assertEquals(PauseState(true, busy = true), pause.state.value)
        pause.set(false)
        advanceUntilIdle()
        assertTrue(stored)
        pause.set(false)
        assertFalse(pause.state.value.canCheck)
        advanceUntilIdle()
        assertEquals(PauseState(true, problem = Problem.Storage), pause.state.value)
        pause.set(false)
        advanceUntilIdle()
        assertTrue(pause.state.value.canCheck)
        assertEquals(listOf(true, false, false), writes)
    }

    @Test fun `unknown device mode blocks checks until a successful retry`() = runTest {
        var available = false
        val pause = AlertPause(this, { check(available); true }, { fail() })
        advanceUntilIdle()
        assertEquals(PauseState(problem = Problem.Storage), pause.state.value)
        pause.set(false)
        available = true
        pause.retry()
        advanceUntilIdle()
        assertEquals(PauseState(true), pause.state.value)
    }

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
                is AlertAction.Configure -> AlertSettings(123L, it.scope)
                AlertAction.Check -> throw ChatFailure(Problem.Network)
                else -> AlertSettings()
            }
        }
        alerts.run(AlertAction.Check)
        val enable = AlertAction.Configure(AlertScope())
        alerts.run(enable)
        alerts.run(enable)
        advanceUntilIdle()
        assertEquals(123L, alerts.state.value.checked)
        alerts.run(enable)
        alerts.run(AlertAction.Check)
        advanceUntilIdle()
        assertEquals(AlertSettings(123L, problem = Problem.Network), alerts.state.value)
        val expand = AlertAction.Configure(AlertScope(channels = true))
        alerts.run(expand)
        advanceUntilIdle()
        assertEquals(AlertSettings(123L, expand.scope), alerts.state.value)
        alerts.run(expand)
        alerts.run(AlertAction.Check)
        advanceUntilIdle()
        assertEquals(AlertSettings(123L, expand.scope, problem = Problem.Network), alerts.state.value)
        val both = AlertAction.Configure(AlertScope(channels = true, words = true))
        alerts.run(both)
        advanceUntilIdle()
        alerts.run(both)
        assertEquals(AlertSettings(123L, both.scope), alerts.state.value)
        alerts.run(AlertAction.Disable)
        advanceUntilIdle()
        assertEquals(AlertSettings(), alerts.state.value)
        assertEquals(listOf(enable, AlertAction.Check, expand, AlertAction.Check, both, AlertAction.Disable), actions)
    }
}
