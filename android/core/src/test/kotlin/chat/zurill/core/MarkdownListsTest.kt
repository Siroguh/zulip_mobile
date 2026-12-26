package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class MarkdownListsTest {
    private fun Selection.enter() = continueList(insert("\n").text, start + 1)

    @Test fun `return carries the exact marker and indentation and a second return ends the list`() {
        for (marker in listOf("* ", "  + ", "\t- ", "  9. ")) {
            val text = "Intro\n${marker}🚀"
            val next = Selection(text, text.length).enter()!!
            assertEquals("$text\n" + marker.replace("9.", "10."), next.text)
            assertEquals(Selection("$text\n", text.length + 1), next.enter())
        }
        assertEquals(Selection("- ab\n- cd", 7), Selection("- abcd", 4).enter())
    }

    @Test fun `leave replacements pastes literal examples and code alone`() {
        assertNull(Selection("* abc", 3, 5).enter())
        assertNull(Selection("* abc", 5).continueList("* xyz\n", 6))
        assertNull(Selection("* abc", 5).continueList("* abc\ndef", 9))
        for (text in listOf("```\n* literal", "text\n```py\n1. example", "**bold**", "\\* example", "-x", "12:30", "9".repeat(50) + ". test"))
            assertNull(Selection(text, text.length).enter())
    }

    @Test fun `indent and outdent preserve the selected items without crossing code or touching adjacent lines`() {
        val select = "- 🚀\n  + moon\n```\n1. literal\n```\n1. more\n"
        val original = Selection("start\n${select}* end", 6, 6 + select.length)
        val indented = original.indentList(true)!!
        assertEquals("start\n  - 🚀\n    + moon\n```\n1. literal\n```\n  1. more\n* end", indented.text)
        assertEquals(original, indented.indentList(false))
        assertEquals(Selection("- hi", 0), Selection("  - hi", 1).indentList(false))
        assertEquals(Selection("  1. abc", 7), Selection("1. abc", 5).indentList(true))
        assertNull(Selection("not a list", 2).indentList(true))
        assertNull(Selection("```\n* x", 7).indentList(true))
    }
}
