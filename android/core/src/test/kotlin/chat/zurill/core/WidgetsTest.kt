package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class WidgetsTest {
    @Test fun `commands distinguish real widgets, parse list markers and preserve colons inside descriptions`() {
        assertNull(widgetCommand("/polling Who?"))
        assertNull(widgetCommand("Quote\n/todo List"))
        val draft = WidgetDraft(WidgetKind.Tasks, " Release ", listOf(DraftItem("Check", "Meet: noon"), DraftItem(), DraftItem("Ship")))
        assertTrue(draft.valid)
        assertFalse(draft.copy(items = listOf(DraftItem("Check: part 1"))).valid)
        assertFalse(draft.copy(items = listOf(DraftItem("Test"), DraftItem(" Test "))).valid)
        assertEquals("/todo Release\n- Check: Meet: noon\n- Ship", draft.markdown())
        val list = widgetCommand(draft.markdown())!!
        assertEquals("Meet: noon", list.items.first().description)
        assertEquals("1,canned", list.items.last().key)
        assertEquals(listOf("Yes", "No", "Maybe"), widgetCommand("/poll\n * Yes\n-No\nMaybe")!!.items.map { it.label })
    }

    @Test fun `readers may vote independently and add options but only the author may edit a question`() {
        val poll = widgetCommand("/poll Lunch?\nCafe\nPark")!!
        fun MessageWidget.applyAs(reader: Long, action: WidgetAction) = apply(action, reader, 2)
        val rename = WidgetAction.Rename(WidgetKind.Poll, "Dinner?")
        assertEquals(poll, poll.applyAs(1, rename))
        assertEquals("Dinner?", poll.applyAs(2, rename).title)
        val vote = poll.toggle(poll.items.first(), 1)
        val voted = poll.applyAs(1, vote).applyAs(1, vote).applyAs(2, vote)
        assertEquals(setOf(1L, 2L), voted.items.first().voters)
        assertEquals(setOf(2L), voted.applyAs(1, voted.toggle(voted.items.first(), 1)).items.first().voters)
        assertTrue(poll.items.first().voters.isEmpty())
        assertEquals(poll, poll.applyAs(1, WidgetAction.Add(WidgetKind.Poll, 1, "Cafe")))
        assertEquals(poll, poll.applyAs(1, WidgetAction.Add(WidgetKind.Poll, 1001, "Beach")))
        val full = poll.applyAs(1, WidgetAction.Add(WidgetKind.Poll, 1000, "Beach"))
        assertNull(full.nextIndex(1))
        assertEquals(1, full.nextIndex(2))
    }
}
