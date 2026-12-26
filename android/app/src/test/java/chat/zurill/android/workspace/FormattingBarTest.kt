package chat.zurill.android.workspace

import chat.zurill.android.R
import chat.zurill.core.Format
import chat.zurill.core.Selection
import org.junit.Assert.*
import org.junit.Test

class FormattingBarTest {
    @Test fun `formatting buttons have distinct icons and accessible names and use one smart code action`() {
        val tools = FormattingTool.entries
        assertEquals(Format.entries.toSet() - setOf(Format.Math, Format.CodeBlock), tools.mapNotNull { it.format }.toSet())
        assertEquals(tools.size, tools.distinctBy { it.icon }.size)
        assertEquals(tools.size, tools.distinctBy { it.label }.size)
        val code = requireNotNull(tools.single { it.format == Format.InlineCode }.format)
        assertEquals("`word`", Selection("word", 0, 4).format(code).text)
        assertEquals("```\n\n```\n", Selection("", 0).format(code).text)
        assertEquals("```\nx\ny\n```\n", Selection("x\ny", 0, 3).format(code).text)
    }

    @Test fun `write is last when available and opens the panel without formatting the selection`() {
        val selection = Selection("draft", 1, 4)
        val last = FormattingTool.entries.last()
        assertEquals(R.string.write_opencode, last.label)
        assertNull(last.action(selection, null) { fail() })
        var opened = false
        val action = last.action(selection, { opened = true }) { fail() }
        assertFalse(opened)
        requireNotNull(action).invoke()
        assertTrue(opened)
    }
}
