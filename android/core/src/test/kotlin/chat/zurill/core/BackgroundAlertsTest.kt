package chat.zurill.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class BackgroundAlertsTest {
    @Test fun `lock screen consent grants no fields and cannot promote an in flight check`() {
        val fields = AlertDetails(true, true, true)
        val optedIn = fields.copy(lockScreen = true)
        assertFalse(AlertSettings().details.lockScreen)
        assertNull(AlertDetails(lockScreen = true).forDelivery(false).preview("Sender", "Channel", "Topic", null, "Text"))
        assertTrue(fields.hidesAnyOf(optedIn))
        assertFalse(optedIn.hidesAnyOf(fields))
        assertEquals(AlertDetails(), fields.forDelivery(false).forDelivery(true, fields))
        assertEquals(AlertDetails(), fields.forDelivery(true).forDelivery(false, fields))
        for (unlocked in listOf(false, true)) {
            assertEquals(optedIn, optedIn.forDelivery(unlocked))
            assertEquals(AlertDetails(), fields.forDelivery(unlocked, optedIn))
            assertEquals(AlertDetails(), optedIn.forDelivery(unlocked, fields))
            assertEquals(AlertDetails(), optedIn.forDelivery(unlocked, optedIn.copy(message = false)))
        }
    }

    @Test fun `each field requires its own consent and display text stays bounded on one line`() {
        val all = AlertDetails(true, true, true)
        fun preview(details: AlertDetails) = details.preview("  Alex\nRivera", "design", "New\u202e icon", null, "🚀".repeat(181))
        assertNull(preview(AlertSettings().details))
        for (details in listOf(AlertDetails(sender = true), AlertDetails(destination = true), AlertDetails(message = true), all)) {
            val result = requireNotNull(preview(details))
            assertEquals(if (details.sender) "Alex Rivera" else null, result.sender)
            assertEquals(if (details.destination) "#design › New icon" else null, result.thread)
            assertEquals(if (details.message) "🚀".repeat(179) + "…" else null, result.text)
            assertEquals(details != all, details.hidesAnyOf(all))
            assertFalse(all.hidesAnyOf(details))
        }
        assertEquals("#design", all.preview(null, "design", "", null, null)?.thread)
        assertNull(all.preview(" ", null, "orphan topic", null, "\n"))
    }

    @Test fun `preview changes stay local to the account and do not switch delivery or reset scope on failure`() = runTest {
        val periodic = AlertSettings(123, AlertScope(true, true))
        val instant = AlertSettings(instant = InstantAlerts(82, InstantStatus.Active))
        val first = BackgroundAlerts(this) { action ->
            if (action == AlertAction.Load) periodic else {
                val details = (action as AlertAction.Details).details
                if (details.message) error("storage")
                periodic.copy(details = details)
            }
        }
        val second = BackgroundAlerts(this) { action ->
            if (action == AlertAction.Load) instant else instant.copy(details = (action as AlertAction.Details).details)
        }
        first.run(AlertAction.Load)
        second.run(AlertAction.Load)
        advanceUntilIdle()
        val sender = AlertDetails(sender = true, lockScreen = true)
        first.run(AlertAction.Details(sender))
        advanceUntilIdle()
        assertEquals(periodic.copy(details = sender), first.state.value)
        assertEquals(instant, second.state.value)
        val message = AlertDetails(message = true)
        first.run(AlertAction.Details(message))
        second.run(AlertAction.Details(message))
        advanceUntilIdle()
        assertEquals(periodic.copy(details = sender, problem = Problem.Storage), first.state.value)
        assertEquals(instant.copy(details = message), second.state.value)
    }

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
        assertEquals(AlertCursor(42, listOf(direct, AlertTarget(40, null), AlertTarget(41, null))), previous.advance(42,
            listOf(AlertTarget(41, null), direct, AlertTarget(40, null))))
    }

    @Test fun `topics use channel and normalized topic while DMs use every participant`() {
        val mention = AlertTarget(101, null, topic = AlertTarget.topic(10, "Plans"))
        val activity = AlertTarget(102, null, true, AlertTarget.topic(10, "PLANS"))
        assertEquals(mention.conversation, activity.conversation)
        assertNotEquals(activity.conversation, AlertTarget.topic(11, "Plans"))
        assertNotEquals(activity.conversation, AlertTarget.topic(10, ""))
        assertNotEquals(AlertTarget(1, null).conversation, AlertTarget(2, null).conversation)
        val dm = AlertTarget(103, setOf(3, 1, 2))
        assertEquals(dm.conversation, AlertTarget(104, setOf(1, 2, 3)).conversation)
        assertNotEquals(dm.conversation, AlertTarget(105, setOf(1, 2)).conversation)
        val cursor = AlertCursor(103, listOf(mention, activity, dm))
        assertEquals(listOf(mention, dm), cursor.advance(103, listOf(dm, activity.copy(topic = AlertTarget.topic(10, "Moved")), mention)).targets)
    }

    @Test fun `push reconciles pending registration rotation and refresh without overlapping requests`() {
        val current = PushDevice(82, 100, null, 5, "token", null)
        fun plan(remote: PushDevice?, now: Long = 101) = PushPlan.reconcile(remote, 5, "token", now, automatic = true)
        assertEquals(PushPlan(InstantStatus.Unconfirmed, true, true), plan(null))
        assertEquals(PushPlan(InstantStatus.Active), plan(current))
        assertEquals(PushPlan(InstantStatus.Unconfirmed, true, false), plan(current.copy(keyId = 4)))
        assertEquals(PushPlan(InstantStatus.Unconfirmed, false, true), plan(current.copy(tokenId = "old")))
        assertEquals(PushPlan(InstantStatus.Unconfirmed, false, true), plan(current, 100 + 30 * 86400L))
        assertEquals(PushPlan(InstantStatus.Pending), plan(current.copy(pendingId = "another", tokenId = null)))
        assertEquals(PushPlan(InstantStatus.UpdateApp), plan(current.copy(issue = PushIssue.UpdateApp)))
    }

    @Test fun `instant and periodic alerts cannot both be enabled and removal can be retried`() = runTest {
        val actions = mutableListOf<AlertAction>()
        val unregister = AlertAction.Unregister(82)
        val alerts = BackgroundAlerts(this) {
            actions += it
            when (it) {
                AlertAction.Register -> AlertSettings(instant = InstantAlerts(82, InstantStatus.Pending))
                unregister -> AlertSettings(instant = InstantAlerts(82, InstantStatus.Removing))
                else -> AlertSettings(checked = 123)
            }
        }
        fun run(action: AlertAction) { alerts.run(action); advanceUntilIdle() }
        val periodic = AlertAction.Configure(AlertScope())
        run(unregister)
        run(AlertAction.Register)
        run(periodic)
        run(unregister)
        run(AlertAction.Register)
        run(unregister)
        run(periodic)
        run(AlertAction.Register)
        assertEquals(listOf(AlertAction.Register, unregister, unregister, periodic), actions)
    }

    @Test fun `checks and removals are bound to the reviewed device and never opt back in`() = runTest {
        val check = AlertAction.CheckRegistration(82)
        val remove = AlertAction.Unregister(82)
        val actions = mutableListOf<AlertAction>()
        val alerts = BackgroundAlerts(this) { action ->
            actions += action
            when (action) {
                AlertAction.Load -> AlertSettings(instant = InstantAlerts(82, InstantStatus.Pending))
                check -> AlertSettings(registrationRemoved = true)
                AlertAction.Register -> AlertSettings(instant = InstantAlerts(83, InstantStatus.Active))
                else -> error("Stale registration action")
            }
        }
        fun run(action: AlertAction) { alerts.run(action); advanceUntilIdle() }
        run(AlertAction.Load)
        run(AlertAction.Register)
        run(check)
        assertTrue(alerts.state.value.registrationRemoved)
        run(check)
        run(remove)
        run(AlertAction.Register)
        run(check)
        run(remove)
        assertEquals(listOf(AlertAction.Load, check, AlertAction.Register), actions)
        assertEquals(83L, alerts.state.value.instant?.device)
        assertFalse(check.matches(InstantAlerts(82, InstantStatus.Removing)))
        assertFalse(check.matches(null))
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
