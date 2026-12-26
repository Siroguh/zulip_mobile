package chat.zurill.core

import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class LinkShortcutsTest {
    private val rule = LinkRule("#(?P<id>[0-9]+)", "https://issues.example.org/{id}", "#1", "#{id}",
        listOf("https://old.example.org/tasks/{id}", "https://issues.example.org/search{?id}"))
    private val shortcuts = LinkShortcuts(listOf(Linkifier(8, rule)))
    private fun LinkShortcuts.convert(text: String) = suggest(Selection(text, text.length))?.replacement

    @Test fun `batch paste combines native and custom links while undo keeps exact URLs including alternatives`() = runTest {
        val links = TopicLinks("https://chat.example.org")
        val state = Workspace(subscriptions = mapOf(10L to Subscription(Channel(10, "design"))))
        val url = "https://issues.example.org/42"
        val other = "https://old.example.org/tasks/05"
        val native = "https://chat.example.org/#narrow/channel/10-design"
        val before = Selection("📬 $url  after", 4 + url.length)
        val unchanged = "``\n$url\n`` [see $other here](https://other.example.org)"
        val literal = before.insert("$url $native\n$unchanged\n$other")
        val paste = links.formatPaste(before, literal, state, 525, shortcuts)!!
        assertEquals(before.insert("$url #**design**\n$unchanged\n$other"), paste.stop()!!.current)
        val result = paste.finish()
        assertEquals(before.insert("#42 #**design**\n$unchanged\n#05"), result.current)
        assertEquals(literal, result.plain)
        assertNull(result.pending)
        assertNull(shortcuts.convert("``\n$url"))
        assertNull(shortcuts.convert("[see $url"))
        assertNull(links.formatPaste(Selection("[see ", 5), Selection("[see $url", 5 + url.length), state, 525, shortcuts))
        val label = Selection("Link", 0, 4)
        assertEquals(label.insert("[Link]($url)"), links.formatPaste(label, label.insert(url), state, 525, shortcuts)!!.finish().current)
    }

    @Test fun `automatic linkifier conversion cannot add active Markdown or commands to a draft`() {
        val url = "https://issues.example.org/42"
        for (prefix in listOf("@**all** ", "/poll ", "/me ", "`", "[", "#**channel>", "@*")) {
            val dangerous = rule.copy(pattern = com.google.re2j.Pattern.quote(prefix) + "(?P<id>[0-9]+)", reverse = prefix + "{id}")
            val links = LinkShortcuts(listOf(Linkifier(1, dangerous)))
            assertEquals(prefix + "42", links.convert(url))
            assertNull(links.automatic(url))
        }
    }

    @Test fun `shorten only the URL at the cursor with UTF-16 offsets and exact round trips`() {
        val url = "https://issues.example.org/123"
        val text = "📌 $url\n$url"
        assertEquals(Selection("📌 #123\n$url", 7), shortcuts.suggest(Selection(text, 14))!!.apply())
        assertEquals("#123", shortcuts.suggest(Selection(text, 3, 3 + url.length))!!.replacement)
        assertNull(shortcuts.suggest(Selection(text, 4, 10)))
        assertEquals("#01", shortcuts.convert("https://old.example.org/tasks/01"))
        assertEquals("#1", shortcuts.convert("https://issues.example.org/search?id=1"))
        for (invalid in listOf("$url#details", "$url/", "$url?q=abc", "$url.", "<$url>", "[x]($url)", "```\n$url",
            "$url%0A", "$url%32", "$url%ff", "https://issues.example.org.evil/123", "https://issues.example.org/abc"))
            assertNull(invalid, shortcuts.convert(invalid))
    }

    @Test fun `support scalar RFC expressions, unicode, escaped braces and absent values`() {
        val tags = LinkRule("T(?P<name>[\\pL.]+)(?:-(?P<n>[0-9]+))?", "https://example.org/{name}{?n}",
            "Té", "T{name}")
        val tagLinks = LinkShortcuts(listOf(Linkifier(1, tags)))
        assertEquals("Té.a", tagLinks.convert("https://example.org/%C3%A9.a"))
        assertNull(tagLinks.convert("https://example.org/%C3%A9.a?n=4"))
        val template = LinkTemplate.parse("https://example.org/{+path}{/id}{;v}{?q,page}{&lang}{#section}")!!
        val values = mapOf("path" to "a/b", "id" to "ü", "v" to "", "q" to "a+b & c", "page" to "2", "lang" to "es", "section" to "1")
        val url = "https://example.org/a/b/%C3%BC;v?q=a%2Bb%20%26%20c&page=2&lang=es#1"
        assertEquals(url, template.expand(values))
        assertEquals(values, template.extract(url))
        assertEquals("%F0%9F%93%8C", LinkTemplate.parse("{id:1}")!!.expand(mapOf("id" to "📌X")))
        val braces = rule.copy(pattern = "\\{(?P<id>[0-9]+)\\}", reverse = "{{{id}}}")
        assertEquals("{12}", LinkShortcuts(listOf(Linkifier(1, braces))).convert("https://issues.example.org/12"))
    }

    @Test fun `first matching rule wins and a conflicting shorthand is not suggested`() {
        val priority = Linkifier(6, LinkRule("#(?P<n>[0-9]{2})", "https://two.example.org/{n}"))
        val bad = Linkifier(7, rule.copy(pattern = "("))
        val large = Linkifier(9, rule.copy(pattern = "(a{1000}){1000}"))
        val ordered = LinkShortcuts(listOf(bad, large, priority, Linkifier(8, rule)))
        assertNull(ordered.convert("https://issues.example.org/42"))
        assertEquals("#420", ordered.convert("https://issues.example.org/420"))
        assertEquals(listOf("https://two.example.org/42", "https://issues.example.org/7", "https://two.example.org/10"),
            ordered.links("#42 #7 (#10), not#2 #1a").map { it.url })
    }
}
