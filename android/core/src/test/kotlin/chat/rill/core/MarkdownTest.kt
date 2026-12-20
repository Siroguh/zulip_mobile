package chat.rill.core

import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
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
