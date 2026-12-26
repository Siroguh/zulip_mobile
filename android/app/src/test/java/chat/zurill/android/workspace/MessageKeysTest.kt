package chat.zurill.android.workspace

import org.junit.Assert.*
import org.junit.Test

class MessageKeysTest {
    @Test fun `a missing reading key keeps a visible neighbor at its offset or picks the closest older row`() {
        val ids = listOf(10L, 15L, 25L, 40L)
        assertNull(ids.replacementPosition(25) { error("stable key") })
        assertEquals(2 to -48, ids.replacementPosition(30) { listOf(30L to -6, 20L to 12, 15L to 48) })
        assertEquals(1 to 0, ids.replacementPosition(30) { emptyList() })
        assertEquals(3 to 0, ids.replacementPosition(5) { emptyList() })
        assertEquals(0 to 0, ids.replacementPosition(45) { emptyList() })
        assertNull(emptyList<Long>().replacementPosition(10) { emptyList() })
    }

    @Test fun `focus skips muted and stale rows and uses the full window for scroll offsets`() {
        val ids = listOf(10L, 15L, 20L, 25L, 30L, 40L)
        val order = listOf(10L, 20L, 30L, 40L)
        val visible = { listOf(35L, 30L, 25L, 20L, 15L) }
        assertEquals(20L, order.focusTarget(null, true, visible))
        assertEquals(30L, order.focusTarget(null, false, visible))
        assertNull(order.focusTarget(null, true) { listOf(25L) })
        assertEquals(30L, order.focusTarget(20L, true) { error("unneeded") })
        assertEquals(20L, order.focusTarget(30L, false) { error("unneeded") })
        assertNull(order.focusTarget(40L, true, visible))
        assertNull(order.focusTarget(10L, false, visible))
        assertNull(order.focusTarget(25L, false, visible))
        assertEquals(0, ids.displayIndex(40))
        assertEquals(3, ids.displayIndex(20))
        assertEquals(5, ids.displayIndex(10))
        assertEquals(-1, ids.displayIndex(35))
        assertEquals(-1, ids.displayIndex(null))
    }
}
