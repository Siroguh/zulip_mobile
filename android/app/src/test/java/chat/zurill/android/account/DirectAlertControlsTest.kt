package chat.zurill.android.account

import android.provider.Settings
import chat.zurill.android.R
import chat.zurill.core.AlertAction
import chat.zurill.core.AlertScope
import chat.zurill.core.AlertSettings
import chat.zurill.core.InstantAlerts
import chat.zurill.core.InstantStatus
import chat.zurill.core.PauseState
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class DirectAlertControlsTest {
    private val checked = AlertSettings(checked = 1L)
    private val ready = PauseState(paused = false)

    @Test fun `start requires enabled checks and current notification and pause permissions`() {
        assertEquals(DirectAlertControl.Start, directAlertControl(checked, true, ready, true, false))
        assertEquals(DirectAlertControl.NeedsChecks, directAlertControl(AlertSettings(), true, ready, true, false))
        assertEquals(DirectAlertControl.Hidden, directAlertControl(null, true, ready, true, false))
        assertEquals(DirectAlertControl.Hidden, directAlertControl(checked, false, ready, true, false))
        assertEquals(DirectAlertControl.Disabled, directAlertControl(checked, true, ready, false, false))
        assertEquals(DirectAlertControl.Disabled, directAlertControl(checked.copy(busy = true), true, ready, true, false))
        for (pause in listOf(PauseState(), PauseState(paused = true), ready.copy(busy = true))) {
            assertEquals(DirectAlertControl.Disabled, directAlertControl(checked, true, pause, true, false))
        }
    }

    @Test fun `only a push registration being removed allows a start with checks`() {
        for (status in InstantStatus.entries) {
            val settings = checked.copy(instant = InstantAlerts(1, status))
            val expected = if (status == InstantStatus.Removing) DirectAlertControl.Start else DirectAlertControl.Hidden
            assertEquals(expected, directAlertControl(settings, true, ready, true, false))
        }
    }

    @Test fun `stop stays available even if permissions or delivery settings change`() {
        val push = AlertSettings(instant = InstantAlerts(1, InstantStatus.Active), busy = true)
        for (settings in listOf(null, AlertSettings(), checked, push)) {
            assertEquals(DirectAlertControl.Stop, directAlertControl(settings, false, PauseState(true), false, true))
        }
    }

    @Test fun `connection issues and message check failures have separate statuses and respect rate limits`() {
        assertEquals(DirectAlertStatus(R.string.direct_alert_on), directAlertStatus(ready, null))
        val expected = mapOf(
            DirectIssue.Connection to DirectAlertStatus(R.string.direct_alert_connection, true),
            DirectIssue.Server to DirectAlertStatus(R.string.direct_alert_server, true),
            DirectIssue.Expired to DirectAlertStatus(R.string.direct_alert_expired, true),
            DirectIssue.RateLimit to DirectAlertStatus(R.string.direct_alert_rate_limit, false),
            DirectIssue.CheckNetwork to DirectAlertStatus(R.string.direct_alert_check_network, true),
            DirectIssue.CheckServer to DirectAlertStatus(R.string.direct_alert_check_server, true),
            DirectIssue.CheckRateLimit to DirectAlertStatus(R.string.direct_alert_check_rate_limit, false),
        )
        for (issue in DirectIssue.entries) assertEquals(expected.getValue(issue), directAlertStatus(ready, issue))
    }

    @Test fun `pause overrides stale issues and retry requires a confirmed resume`() {
        for (issue in listOf<DirectIssue?>(null) + DirectIssue.entries) {
            assertEquals(DirectAlertStatus(R.string.alert_paused, false), directAlertStatus(PauseState(true), issue))
            assertFalse(directAlertStatus(PauseState(), issue).canRetry)
            assertFalse(directAlertStatus(ready.copy(busy = true), issue).canRetry)
        }
    }

    @Test fun `only rate limits block independent unread snapshots and never stop or permission actions`() {
        for (issue in listOf<DirectIssue?>(null) + DirectIssue.entries) {
            val limited = issue == DirectIssue.RateLimit || issue == DirectIssue.CheckRateLimit
            assertEquals(limited, AlertAction.Check.blockedBy(issue))
            assertEquals(limited, AlertAction.Configure(AlertScope(channels = true)).blockedBy(issue))
            assertFalse(AlertAction.Disable.blockedBy(issue))
            assertFalse(AlertAction.Load.blockedBy(issue))
            assertFalse(AlertAction.Register.blockedBy(issue))
            assertFalse(AlertAction.CheckRegistration(1).blockedBy(issue))
        }
    }

    @Test fun `a pending permission result and periodic checks use the latest limit for just their account`() {
        val state = DirectConnections()
        val slot = UUID.randomUUID()
        val other = UUID.randomUUID()
        state.enable(slot)
        state.enable(other)
        val listener = state.listeners.value.getValue(slot)
        val pending = AlertAction.Check
        for (limit in listOf(DirectIssue.RateLimit, DirectIssue.CheckRateLimit)) {
            assertFalse(pending.blockedBy(state.issues.value[slot]))
            state.report(slot, listener, limit)
            assertTrue(pending.blockedBy(state.issues.value[slot]))
            assertFalse(AlertAction.Check.blockedBy(state.issues.value[other]))
            state.report(slot, listener, null)
            assertFalse(AlertAction.Check.blockedBy(state.issues.value[slot]))
        }
    }

    @Test fun `only Android can confirm a battery exception on resume`() {
        assertEquals(BatteryStatus.Optimized, batteryStatus(false, null))
        assertEquals(BatteryStatus.Unchanged, batteryStatus(false, BatteryStatus.Requesting))
        assertEquals(BatteryStatus.Optimized, batteryStatus(false, BatteryStatus.Exempt))
        for (previous in listOf<BatteryStatus?>(null) + BatteryStatus.entries) {
            assertEquals(BatteryStatus.Exempt, batteryStatus(true, previous))
            assertEquals(BatteryStatus.Unavailable, batteryStatus(null, previous))
        }
    }

    @Test fun `opening the package prompt never follows up with a settings screen on its own`() {
        val opened = mutableListOf<Pair<String, String?>>()
        assertTrue(openBatterySettings("org.example") { action, data -> opened.add(action to data) })
        assertEquals(listOf(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to "package:org.example"), opened)
    }

    @Test fun `blocked prompt tries battery settings then app details and tolerates missing handlers`() {
        val opened = mutableListOf<Pair<String, String?>>()
        assertFalse(openBatterySettings("org.example") { action, data ->
            opened.add(action to data)
            throw SecurityException()
        })
        assertEquals(listOf(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS to "package:org.example",
            Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS to null,
            Settings.ACTION_APPLICATION_DETAILS_SETTINGS to "package:org.example",
        ), opened)
    }
}
