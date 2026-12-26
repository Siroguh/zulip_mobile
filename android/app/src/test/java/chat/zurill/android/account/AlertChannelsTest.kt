package chat.zurill.android.account

import android.app.NotificationManager
import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class AlertChannelsTest {
    private val first = UUID.fromString("aabbcc00-0000-4000-8000-000000000001")
    private val other = UUID.fromString("aabbcc00-0000-4000-8000-000000000002")
    private val account = AlertChannel(first)
    private val demo = AlertChannel(first, demo = true)

    @Test fun `the full login slot selects the same channel after restart even when display codes collide`() {
        assertEquals(account.code, AlertChannel(other).code)
        assertNotEquals(account.id, AlertChannel(other).id)
        assertNotEquals(account.sample, AlertChannel(other).sample)
        assertNotEquals(account.id, demo.id)
        for (sound in AlertSound.entries) {
            val route = AlertChannel(first).route(true, AlertSound.Default, sound)
            assertEquals(account.id, route.id)
            assertEquals(sound, route.sound)
            assertEquals(sound != AlertSound.Blocked, route.allowed)
        }
    }

    @Test fun `restart cleans up signed out and temporary channels but retains live and original restrictions`() {
        val retained = setOf(account.id)
        assertTrue(AlertChannel.obsolete(demo.id, retained))
        assertTrue(AlertChannel.obsolete(AlertChannel(other).id, retained))
        assertFalse(AlertChannel.obsolete(account.id, retained))
        assertFalse(AlertChannel.obsolete(AlertChannel.SHARED, emptySet()))
        assertFalse(AlertChannel.obsolete("other", emptySet()))
    }

    @Test fun `app and original channel blocks win over every individual choice`() {
        for (channel in listOf(account, demo)) for (sound in listOf<AlertSound?>(null) + AlertSound.entries) {
            val denied = channel.route(false, AlertSound.Default, sound)
            assertFalse(denied.allowed)
            assertNull(denied.id)
            val blocked = channel.route(true, AlertSound.Blocked, sound)
            assertFalse(blocked.allowed)
            assertEquals(AlertChannel.SHARED, blocked.id)
        }
    }

    @Test fun `only an unmigrated login may use the old channel and never as a bypass`() {
        assertFalse(account.route(true, null, null).allowed)
        assertFalse(demo.route(true, AlertSound.Custom, null).allowed)
        assertEquals(AlertRoute(AlertChannel.SHARED, AlertSound.Silent), account.route(true, AlertSound.Silent, null))
        assertFalse(account.route(true, AlertSound.Custom, AlertSound.Blocked).allowed)
        assertEquals(AlertRoute(account.id, AlertSound.Silent), account.route(true, AlertSound.Custom, AlertSound.Silent))
        assertEquals(AlertRoute(account.id, AlertSound.Default), account.route(true, null, AlertSound.Default))
    }

    @Test fun `silent categories can still deliver and never claim an audible tone`() {
        assertEquals(AlertSound.Blocked, AlertSound.of(NotificationManager.IMPORTANCE_NONE, true, true))
        assertEquals(AlertSound.Silent, AlertSound.of(NotificationManager.IMPORTANCE_LOW, true, true))
        assertEquals(AlertSound.Silent, AlertSound.of(NotificationManager.IMPORTANCE_HIGH, false, false))
        assertEquals(AlertSound.Default, AlertSound.of(NotificationManager.IMPORTANCE_DEFAULT, true, true))
        assertEquals(AlertSound.Custom, AlertSound.of(NotificationManager.IMPORTANCE_DEFAULT, true, false))
    }

    @Test fun `pause clears all real categories and sign out clears just one including previous versions and samples`() {
        for (tag in listOf("$first", "$first:${UUID.randomUUID()}", "test:$first", account.sample)) {
            for (id in listOf(account.id, AlertChannel.SHARED)) {
                assertTrue(AlertChannel.shouldClear(id, tag, first))
                assertFalse(AlertChannel.shouldClear(id, tag, other))
                assertTrue(AlertChannel.shouldClear(id, tag, null))
            }
        }
        assertFalse(AlertChannel.shouldClear(demo.id, demo.sample, null))
        assertFalse(AlertChannel.shouldClear("unrelated", account.sample, null))
        assertTrue(AlertChannel.shouldClear(AlertChannel.SHARED, "sample", null))
    }
}
