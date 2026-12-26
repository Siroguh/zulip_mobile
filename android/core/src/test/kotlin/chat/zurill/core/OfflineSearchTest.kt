package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class OfflineSearchTest {
    private val first = OfflineRow(1, "a", "Design", "Alex", 1, "Check layout", true)
    private val second = first.copy(id = 2, key = "b", title = "Mobile", sender = "Pat", text = "Layout")
    private val copy = OfflineCopy(10, listOf(first, second, first.copy(id = 3, unread = false),
        first.copy(id = 4, sender = "Pat", text = "Done", unread = false)))
    private val search = OfflineSearch(copy)

    @Test fun `unread filter and text must match the same row and keep surrounding context`() {
        val threads = search.find("  LAYOUT ", true)
        assertEquals(listOf(2L, 1L), threads.map { it.latest.id })
        assertEquals(listOf(1L, 3L, 4L), threads.last().messages.map { it.id })
        assertEquals(listOf(0), threads.last().matches)
        assertTrue(search.find("done", true).isEmpty())
        assertSame(threads.last().messages, search.find("done", false).single().messages)
        assertEquals(2, copy.rows.count { it.unread })
    }

    @Test fun `return chronological positions and sort threads by newest matching message`() {
        assertEquals(listOf(0, 1), search.find("alex", false).single().matches)
        assertEquals(listOf(0, 1, 2), search.find("design", false).single().matches)
        assertEquals(listOf(4L, 2L), search.find(" ", false).map { it.latest.id })
        assertEquals(listOf(2L, 1L), search.find("", true).map { it.latest.id })
        assertEquals(second, search.find("pat", true).single().latest)
        assertTrue(OfflineSearch(OfflineCopy(10, emptyList())).find("", false).isEmpty())
    }
}
