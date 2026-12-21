package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class OrganizationProfileTest {
    private val before = OrganizationProfile("First", "Welcome")

    @Test fun `organization type can be selected once advertised and cannot be reset to unspecified`() {
        val initial = before.copy(type = OrganizationType.Unspecified)
        val chosen = before.copy(type = OrganizationType.Community)
        assertFalse(before.canChangeTo(chosen))
        assertTrue(initial.canChangeTo(chosen))
        assertFalse(chosen.canChangeTo(initial))
        assertFalse(chosen.canChangeTo(before))
        assertTrue(chosen.canChangeTo(chosen.copy(type = OrganizationType.Personal)))
        val renamed = initial.copy(name = "Team")
        assertEquals(chosen.copy(name = "Team"), chosen.applyEdits(initial, renamed))
        assertEquals(chosen.copy(name = "Team"), renamed.applyEdits(initial, chosen))
        assertNull(before.applyEdits(initial, chosen).type)
    }

    @Test fun `preserve other people's edits to untouched fields when reviewing conflicts`() {
        val mine = before.copy(description = "")
        val theirs = before.copy(name = "Second")
        assertEquals(OrganizationProfile("Second", ""), theirs.applyEdits(before, mine))
        assertEquals(OrganizationProfile("Second", ""), mine.applyEdits(before, theirs))
    }

    @Test fun `use Unicode character limits with no truncation and allow clearing just the description`() {
        val atLimit = OrganizationProfile("📌".repeat(40), "📌".repeat(1000))
        assertTrue(atLimit.valid)
        assertFalse(atLimit.copy(name = atLimit.name + "1").valid)
        assertFalse(atLimit.copy(description = atLimit.description + " ").valid)
        assertTrue(before.copy(description = "").valid)
        assertFalse(before.copy(name = "  ").valid)
        assertFalse(before.copy(name = "First\nSecond").valid)
    }
}
