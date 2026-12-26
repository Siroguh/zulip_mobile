package chat.zurill.core

import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
    @Test fun `formatted paste keeps original selection boundaries and offers literal undo`() {
        val selection = Selection("a OLD b", 2, 5)
        val html = """<b>Bold</b> <i>and</i> <a href="https://example.org/a(b)">link</a> <code>code</code>"""
        val result = selection.formattedPaste("Bold and link code", html)!!
        assertEquals("a **Bold** *and* [link](https://example.org/a%28b%29) `code` b", result.current.text)
        assertEquals("a Bold and link code b", result.plain.text)
        assertNull(selection.formattedPaste("Bold", "<b>extra</b>"))
        assertNull(selection.formattedPaste("link", "<a href='javascript:void(0)'>link</a>"))
        assertNull(Selection("```\n", 4).formattedPaste("Bold", "<b>Bold</b>"))
        assertEquals("1. first\n2. second", Selection("", 0).formattedPaste("first\nsecond", "<ol><li>first</li><li>second</li></ol>")?.current?.text)
        assertEquals("````\nx```y\n````", Selection("", 0).formattedPaste("x```y", "<pre>x```y</pre>")?.current?.text)
    }

    @Test fun `spreadsheet cells use the first row as headings and undo restores tabs and line endings`() {
        val data = "Name\tNote\r\nAlex\ta|b\r\n"
        val result = Selection("", 0).spreadsheetPaste(data)!!
        assertEquals("| Name | Note |\n| --- | --- |\n| Alex | a\\|b |\n", result.current.text)
        assertEquals(data, result.plain.text)
        assertNull(Selection("", 0).spreadsheetPaste("a\tb\nc"))
        assertNull(Selection("", 0).spreadsheetPaste("\t"))
    }

    @Test fun `action toggling shifts the selection without replacing it and honors message normalization`() {
        val original = Selection("\n🚀 launches", 1, 3)
        val action = original.toggleAction()
        assertEquals(Selection("\n/me 🚀 launches", 5, 7), action)
        assertTrue(action.text.isActionMessage())
        assertEquals(original, action.toggleAction())
        assertEquals(Selection("ok", 0, 2), Selection("/me ok", 1, 6).toggleAction())
        assertEquals(Selection("/me ", 4), Selection("", 0).toggleAction())
        for (literal in listOf("/ME runs", " /me runs", "/me\nruns", "/me  ", "/message", "say /me runs"))
            assertFalse(literal.isActionMessage())
    }

    @Test fun `mention completion replaces just the current token and preserves the rest of the draft`() {
        val maya = Person(2, "Maya Chen").mention()
        val query = Selection("Hi @ma, see @Lee", 6).mentionQuery()!!
        assertEquals("Hi @**Maya Chen|2**, see @Lee", query.complete(maya).text)
        assertEquals("Hi @_**Maya Chen|2**, see @Lee", query.toggle().mentionQuery()!!.complete(maya).text)
        assertEquals("@_*Design team* ", Selection("@_De", 4).mentionQuery()!!.complete(Mention("Design team", MentionKind.Group, 9)).text)
        for (text in listOf("user@example", "@**Maya Chen|2** ", "@first\nsecond", "\\@text", "@*Design team*")) {
            assertNull(Selection(text, text.length).mentionQuery())
        }
        assertNull(Selection("@Maya", 1, 5).mentionQuery())
    }

    @Test fun `email and profile matches replace the full trigger without leaking aliases into markdown`() {
        val directory = GroupDirectory(emptyMap(), listOf(Person(2, "Maya Chen"), Person(3, "Maya Chen")))
        val aliases = mapOf(2L to listOf("maya@example.org", "PixelMaya"), 3L to listOf("maya@example.net"))
        val text = "📎 @_maya@example.o, see this"
        val query = Selection(text, text.indexOf(',')).mentionQuery()!!
        fun MentionQuery.find(muted: Set<Long> = emptySet()) = matches(directory, 1, muted, false, aliases)
        val match = query.find().single()
        assertEquals("maya@example.org", match.matchedAlias)
        assertEquals("📎 @_**Maya Chen|2**, see this", query.complete(match).text)
        assertTrue(query.find(setOf(2)).isEmpty())
        assertEquals("📎 @maya@example.o, see this", query.toggle().text)
        assertEquals("PixelMaya", Selection("@pixel", 6).mentionQuery()!!.find().single().matchedAlias)
        assertEquals(3L, Selection("@3", 2).mentionQuery()!!.find().single().id)
        for (invalid in listOf("@first user@example.org", "a@maya@example", "@maya@a@b", "`see @maya", "```text\n@maya@example"))
            assertNull(invalid, Selection(invalid, invalid.length).mentionQuery())
    }

    @Test fun `channel broadcasts are suggested only for explicit non-silent channel queries`() {
        val directory = GroupDirectory(emptyMap(), listOf(Person(2, "Allison")))
        fun find(text: String, channel: Boolean) = Selection(text, text.length).mentionQuery()!!.matches(directory, 1, setOf(2), channel)
        assertEquals("@**all**", find("@ev", true).single().markdown())
        assertEquals("@**topic**", find("@to", true).single().markdown())
        assertTrue(find("@al", false).isEmpty())
        assertTrue(find("@_al", true).isEmpty())
        assertTrue(find("@", true).isEmpty())
    }

    @Test fun `selection stays inside formatting and toggling restores surrounding text`() {
        val original = Selection("🚀 Launch now", 3, 9)
        val bold = original.format(Format.Bold)
        assertEquals(Selection("🚀 **Launch** now", 5, 11), bold)
        assertEquals(original, bold.format(Format.Bold))
        assertEquals("🚀 ***Launch*** now", bold.format(Format.Italic).text)
        assertEquals("🚀 [Launch](https://example.org) now", original.format(Format.Link).insert("https://example.org").text)
        assertEquals("**Hello**", Selection("", 0).format(Format.Bold).insert("Hello").text)
    }

    @Test fun `smart code keeps one line inline and offers a tag for blank or multiline selections`() {
        val word = Selection("🚀 ship now", 3, 7)
        val inline = word.format(Format.InlineCode)
        assertEquals("🚀 `ship` now", inline.text)
        assertEquals(word, inline.format(Format.InlineCode))
        val blank = Selection("", 0).format(Format.InlineCode)
        assertEquals(Selection("```\n\n```\n", 4), blank)
        assertEquals(blank, blank.untaggedHeader()!!.codeQuery()!!.complete(null))
        val lines = Selection("x\nprint(1)\npass\ny", 2, 15)
        val block = lines.format(Format.InlineCode)
        assertEquals(lines, block.format(Format.InlineCode))
        val tagged = block.untaggedHeader()!!.codeQuery()!!.complete(CodeLanguage("Python", "py"))
        assertEquals(Selection("x\n```py\nprint(1)\npass\n```\ny", 8), tagged)
        assertEquals(lines, tagged.copy(end = tagged.start + 13).format(Format.InlineCode))
    }

    @Test fun `code completions replace just the tag and respect longer fences and reserved blocks`() = kotlinx.coroutines.runBlocking {
        fun query(text: String) = Selection(text, text.length).codeQuery()
        val python = CodeLanguages.search("PY3").first()
        assertEquals(CodeLanguage("Python", "py3"), python)
        assertEquals("cpp", CodeLanguages.search("cpp").first().tag)
        assertEquals("C#", CodeLanguages.search("c#").first().name)
        assertEquals("JavaScript", CodeLanguages.name("js"))
        assertEquals("latex", CodeLanguages.name("latex"))
        assertEquals(Selection("~~~~py3\n\n~~~~\n", 8), query("~~~~py")!!.complete(python))
        val middle = Selection("```pytho\nprint('🚀')\n```", 5).codeQuery()!!
        assertEquals("py", middle.query)
        assertEquals(Selection("```py3\nprint('🚀')\n```", 7), middle.complete(python))
        for (invalid in listOf("look ```py", "```math", "```quote", "```spoiler", "~~~latex", "```js\nx\n```",
            "~~~~\n```py", "````\n```py", "```py more")) assertNull(invalid, query(invalid))
        assertNull(Selection("~~~py\n@may", 10).mentionQuery())
        assertNotNull(query("~~~py\npass\n~~~\n```js"))
    }

    @Test fun `table formatting starts on a separate paragraph and preserves tabular selections and surrounding text`() {
        val empty = Selection("Intro\nEnd", 5).format(Format.Table)
        assertEquals("Intro\n\n| Name | Column 2 |\n| --- | --- |\n|  |  |\n\nEnd", empty.insert("Name").text)
        val sheet = "Name\tNotes\r\n雪\ta|b\t42\r\n"
        val table = Selection("📊\n\n${sheet}Done", 4, 4 + sheet.length).format(Format.Table)
        assertEquals("📊\n\n| Name | Notes |  |\n| --- | --- | --- |\n| 雪 | a\\|b | 42 |\n\nDone", table.text)
        assertEquals(table.text.indexOf("Done"), table.start)
    }

    @Test fun `Mermaid wraps selected source or selects a replaceable flowchart in an empty block`() {
        val source = "sequenceDiagram\n  A->>B: Hello"
        val range = Selection("Intro\n$source\nEnd", 6, 6 + source.length)
        val diagram = range.format(Format.Mermaid)
        assertEquals("Intro\n```mermaid\n$source\n```\nEnd", diagram.text)
        assertEquals(range, diagram.format(Format.Mermaid))
        val template = Selection("Intro", 5).format(Format.Mermaid)
        assertEquals("Intro\n```mermaid\n$source\n```\n", template.insert(source).text)
    }

    @Test fun `block formatting protects nested fences and preserves unselected lines`() {
        val code = "```bash\nbuild\n```"
        val hidden = Selection("Q: $code Done", 3, 3 + code.length).format(Format.Spoiler)
        assertEquals("Q: \n````spoiler\n$code\n````\n Done", hidden.text)
        val list = Selection("Intro\nA\nB\nC", 6, 10).format(Format.Numbers)
        assertEquals("Intro\n1. A\n2. B\nC", list.text)
        assertEquals("Intro\n* A\n* B\nC", list.format(Format.Bullets).text)
        assertEquals("Intro\nA\nB\nC", list.format(Format.Numbers).text)
    }

    @Test fun `global time includes the chosen date's actual offset`() {
        val meeting = ZonedDateTime.parse("2027-07-12T09:30:00+02:00[Europe/Paris]")
        assertEquals("At <time:2027-07-12T09:30:00+02:00>.", Selection("At .", 3).time(meeting).text)
    }
}
