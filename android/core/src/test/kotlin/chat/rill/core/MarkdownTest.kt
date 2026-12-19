package chat.rill.core

import java.time.ZonedDateTime
import org.junit.Assert.*
import org.junit.Test

class MarkdownTest {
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
