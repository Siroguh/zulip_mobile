package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class OrganizationProfileTest {
    private val before = OrganizationProfile("First", "Welcome")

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
