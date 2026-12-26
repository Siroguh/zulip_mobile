package chat.zurill.android.account

import android.provider.Settings
import chat.zurill.core.AlertSettings
import chat.zurill.core.InstantAlerts
import chat.zurill.core.InstantStatus
import chat.zurill.core.PauseState
import org.junit.Assert.*
import org.junit.Test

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
