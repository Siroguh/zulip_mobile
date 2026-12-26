package chat.zurill.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class PushDevicesTest {
    private val active = PushDevice(42, 100, null, 0, "first", null)
    private val pending = PushDevice(57, 110, null, 2, null, "second")
    private class Client(var devices: List<PushDevice>) : PushClient {
        var fail: Problem? = null
        val tests = mutableListOf<Long>()
        override suspend fun pushDevices(): List<PushDevice> {
            val before = devices
            delay(10)
            return before
        }
        override suspend fun testPush(deviceId: Long) {
            tests.add(deviceId)
            delay(10)
            fail?.let { throw ChatFailure(it) }
        }
    }

    @Test fun `only an active unchanged registration can be tested once per review`() = runTest {
        val client = Client(listOf(active, pending))
        val devices = PushDevices(client, this) { true }
        devices.open(); advanceUntilIdle()
        val panel = devices.state.value!!
        devices.test(panel, 57)
        devices.test(panel, 43)
        assertSame(panel, devices.state.value)
        client.devices = listOf(active.copy(tokenId = "rotated"), pending)
        devices.test(panel, 42); advanceUntilIdle()
        assertEquals(PushNotice.Changed, devices.state.value?.notice)
        assertTrue(client.tests.isEmpty())
        val fresh = devices.state.value!!
        devices.test(panel, 42)
        devices.test(fresh, 42)
        devices.test(fresh, 42)
        advanceUntilIdle()
        assertEquals(listOf(42L), client.tests)
        assertEquals(PushNotice.Accepted, devices.state.value?.notice)
    }

    @Test fun `device updates during preflight cancel the test and reload the latest list`() = runTest {
        val client = Client(listOf(active))
        val devices = PushDevices(client, this) { true }
        devices.open(); advanceUntilIdle()
        val reviewed = devices.state.value!!
        devices.apply(setOf(Change.Registered)); advanceUntilIdle()
        devices.test(reviewed, 42)
        val current = devices.state.value!!
        assertNotSame(reviewed, current)
        devices.test(current, 42); runCurrent()
        client.devices = emptyList()
        devices.apply(setOf(Change.PushDevices)); advanceUntilIdle()
        assertEquals(emptyList<PushDevice>(), devices.state.value?.devices)
        assertTrue(client.tests.isEmpty())
    }

    @Test fun `lost test responses never replay and removal during the write wins`() = runTest {
        val client = Client(listOf(active))
        val devices = PushDevices(client, this) { true }
        devices.open(); advanceUntilIdle()
        client.fail = Problem.Network
        devices.test(devices.state.value!!, 42); advanceTimeBy(15)
        client.devices = listOf(pending)
        devices.apply(setOf(Change.PushDevices)); advanceUntilIdle()
        assertEquals(listOf(42L), client.tests)
        assertEquals(PushNotice.Unconfirmed, devices.state.value?.notice)
        assertEquals(listOf(pending), devices.state.value?.devices)
        devices.apply(setOf(Change.AccessDenied))
        assertNull(devices.state.value)
    }

    @Test fun `push availability and device targeting are independent prerequisites`() = runTest {
        val options = NotificationOptions(emptyList(), push = true, digest = true, cloud = false)
        var settings = PreferenceState(notifications = options, featureLevel = 467)
        val client = Client(listOf(active))
        val devices = PushDevices(client, this) { settings.supportsDevices }
        devices.open(); advanceUntilIdle()
        assertNull(devices.state.value)
        settings = settings.copy(featureLevel = 468)
        devices.open(); advanceUntilIdle()
        devices.test(devices.state.value!!, 42); runCurrent()
        settings = settings.copy(notifications = options.copy(push = false))
        devices.apply(setOf(Change.Preferences(emptyMap(), settings.notifications))); advanceUntilIdle()
        assertNull(devices.state.value)
        assertTrue(client.tests.isEmpty())
    }
}
