package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class MessageBodyTest {
    @Test fun `local review and matching excerpts preserve structure without treating literal HTML as markup`() {
        val source = "## Review\n**Result** and " + "x".repeat(60) + " " + "\$\$r=\\sqrt{2}\$\$" +
            "\n> <script>\n\n| Status | Count |\n| --- | --- |\n| **Ready** | 2 |\n```kotlin\nval a = 1\n```"
        val message = Message(10, Person(1, "Alex"), Conversation.Thread(Channel(20, "Design"), "Layout"), 1,
            localMarkdown(source), false)
        val blocks = message.body.blocks
        assertEquals(2, (blocks.first() as Block.Paragraph).heading)
        assertTrue((blocks[1] as Block.Paragraph).spans.first().bold)
        assertTrue(blocks[2] is Block.Quote)
        assertTrue(message.preview.contains("<script>"))
        assertTrue((blocks[3] as Block.Table).rows.last().first().spans.first().bold)
        assertEquals("val a = 1", (blocks.last() as Block.Code).text)
        val match = LocalMatch.find(message, "sqrt", message.preview)!!
        assertNotNull(match.runs.single { it.math != null }.math?.layout)
        assertEquals(match.excerpt, match.runs.joinToString("") { it.text })
        assertTrue(LocalMatch.find(message, "Result", message.preview)!!.runs.any { it.bold && it.text == "Result" })
    }

    @Test fun `only bounded literal alignments in visible cells apply to their column`() {
        val html = """<table><tr><th style="color: red; TEXT-ALIGN : RIGHT;" align="left">A</th><th>B</th>
            <th style="text-align: rightward">C</th><th style="${" ".repeat(256)}text-align:center">D</th></tr>
            <tr><td align="left">1</td><td align="Center"><span class="highlight">2</span></td>
            <td><div class="spoiler-content"><table><tr><td align="left">secret</td></tr></table></div></td>
            <td aria-hidden="true" style="text-align:right">hidden</td></tr><tr><td>3</td></tr></table>"""
        val body = MessageBody(html)
        val table = body.blocks.single() as Block.Table
        assertEquals(listOf(TableAlignment.Right, TableAlignment.Center, TableAlignment.Default, TableAlignment.Default), table.alignments)
        assertEquals(listOf(4, 4, 1), table.rows.map { it.size })
        assertTrue(table.rows[1][1].spans.single().highlight)
        assertEquals("A B C D 1 2 3", body.preview)
        assertEquals(listOf("1", "2", "", ""), table.export { it.text }.rows[1])
    }

    @Test fun `table export keeps display values and escapes CSV without exposing hidden links or evaluating cells`() {
        val table = Block.Table(listOf(
            listOf(Cell(true, listOf(Run("A, B"))), Cell(true, listOf(Run("He said \"yes\"")))),
            listOf(Cell(false, listOf(Run("=CMD", href = "https://private.example.com"))), Cell(false, listOf(Run("-42.5")))),
            listOf(Cell(false, listOf(Run(" \t+1+2"))), Cell(false, listOf(Run("a\n"), Run("b")))),
            listOf(Cell(false, listOf(Run("雪")))),
        )).export { it.text }
        assertEquals(setOf(0 to 0, 0 to 1), table.headers)
        assertEquals("=CMD", table.rows[1][0])
        assertEquals("\"A, B\",\"He said \"\"yes\"\"\"\r\n\"'=CMD\",\"-42.5\"\r\n\"' \t+1+2\",\"a\nb\"\r\n\"雪\",\"\"\r\n",
            buildString { table.writeCsv(this) })
    }

    @Test fun `Mermaid respects explicit tags and search matches and defers excess diagrams without losing source`() {
        fun code(lang: String, text: String = "flowchart LR; A --&gt; B") =
            """<div class="codehilite" data-code-language="$lang"><pre><code>$text</code></pre></div>"""
        val blocks = MessageBody(code("text") + code("Mermaid") + code("mermaid").repeat(100)).blocks.filterIsInstance<Block.Code>()
        assertEquals(listOf(false) + List(100) { true } + false, blocks.map { it.showDiagram })
        assertTrue(blocks.last().mermaid)
        assertEquals("flowchart LR; A --> B", blocks.last().text)
        val match = MessageBody(code("mermaid", "graph TD; A --&gt; <span class='highlight'>B</span>")).blocks.single() as Block.Code
        assertFalse(match.showDiagram)
        assertTrue(match.mermaid)
        assertEquals("graph TD; A --> B", match.text)
    }

    @Test fun `pending inline images ignore the spinner and share the 300 image render budget`() {
        val tag = """<img class="inline-image image-loading-placeholder" alt="Slide" src="https://elsewhere.org/spinner.svg"
            data-original-src="/user_uploads/1/a/slide%201.png" data-original-dimensions="960x600">"""
        val images = MessageBody("<p>${tag.repeat(301)}</p>").blocks.filterIsInstance<Block.Paragraph>().flatMap { it.spans }.mapNotNull { it.image }
        val first = images.first()
        val format = "840x560.webp"
        assertNull(Thumbnail.from(first, "example.org"))
        assertNull(Thumbnail.from(first, "example.org", "../photo.png"))
        assertNull(Thumbnail.from(first.copy(original = "https://elsewhere.org${first.original}"), "example.org", format))
        val previews = images.mapNotNull { Thumbnail.from(it, "example.org", format) }
        assertEquals(300, previews.size)
        assertTrue(previews.all { it.pending && it.path == "/user_uploads/thumbnail/1/a/slide%201.png/$format" })
    }

    @Test fun `inline images use the original upload and only its matching thumbnail`() {
        val path = "/user_uploads/1/a/photo.png"
        val source = "/user_uploads/thumbnail/1/a/photo.png/840x560.webp"
        val body = MessageBody("""<p>Look: <img alt="Sunrise" class="inline-image" data-original-src="$path"
            data-original-dimensions="720x480" src="$source"></p>""")
        assertEquals("Look: Sunrise", body.preview)
        val image = (body.blocks.single() as Block.Paragraph).spans.last().image!!
        assertEquals(1.5f, image.ratio)
        assertEquals(path, body.images("example.org").single().url)
        assertEquals(source, Thumbnail.from(image, "example.org")?.path)
        for (src in listOf("https://other.example.org$source", source.replace("photo", "other"), source + "?secret", "/spinner.png",
            source.replace("840x560.webp", ".."))) assertNull(Thumbnail.from(image.copy(src = src), "example.org"))
        assertNull(Thumbnail.from(image.copy(original = "https://elsewhere.org$path"), "example.org"))
    }

    @Test fun `hidden video cards keep a usable link and never remove uploaded images or audio`() {
        val html = """<div class="youtube-video message_inline_image"><a href="https://example.org/watch" title="Clip"><img src="/thumb"></a></div>
            <p><audio src="https://cdn.example.org/file" data-original-url="/user_uploads/1/song.mp3" title="Song"></audio></p>
            <div class="message_inline_image"><a href="/user_uploads/1/pic.jpg"><img src="/thumb"></a></div>"""
        val card = MessageBody(html).blocks.first() as Block.LinkPreview
        assertTrue(card.video)
        val hidden = MessageBody(html, true)
        assertTrue(hidden.hasLinkPreviews)
        assertEquals(listOf(card.href, "/user_uploads/1/song.mp3", "/user_uploads/1/pic.jpg"),
            hidden.blocks.map { (it as Block.Paragraph).spans.single().href })
    }

    @Test fun `media-only messages keep a usable link without duplicating named attachments`() {
        val url = "/user_uploads/1/a/photo.png"
        val image = """<div class="message_inline_image"><a href="$url"><img src="/thumbnail"></a></div>"""
        val body = MessageBody(image)
        assertEquals("photo.png", body.preview)
        assertEquals(url, (body.blocks.single() as Block.Paragraph).spans.single().href)
        assertEquals("Photo", MessageBody("""<p><a href="$url">Photo</a></p>$image""").preview)
    }

    @Test fun `previews exclude spoiler bodies and code retains exact whitespace`() {
        val body = MessageBody("""<p>First line</p><div class="spoiler-block"><div class="spoiler-header"><p>Answer</p></div>
            <div class="spoiler-content" aria-hidden="true"><blockquote><p>Secret</p></blockquote></div></div>
            <div class="codehilite" data-code-language="Kotlin"><pre><span></span><code>if (a &lt; b)
    <span class="k">return</span> 1
</code></pre></div>""")
        assertEquals("First line Answer if (a < b) return 1", body.preview)
        val spoiler = body.blocks[1] as Block.Spoiler
        val quote = spoiler.body.single() as Block.Quote
        assertEquals("Secret", (quote.body.single() as Block.Paragraph).spans.single().text)
        val code = body.blocks.last() as Block.Code
        assertEquals("Kotlin", code.language)
        assertEquals("if (a < b)\n    return 1", code.text)
        assertEquals(Syntax.Keyword, code.spans.single().syntax)
        assertEquals("return", code.spans.single().run { code.text.substring(start, end) })
    }

    @Test fun `syntax survives nested search hits without changing code or exposing clickable links`() {
        val html = """<pre><code>🔧<br><span class="nb">print</span>(<span class="s2">"a&amp;b"</span>)<a href="https://example.org">;</a>
<span class="c1"># ok
</span></code></pre>"""
        val body = MessageBody(SearchMatch.literal(html, "", "a&b")!!.content!!)
        val code = body.blocks.single() as Block.Code
        assertEquals("🔧\nprint(\"a&b\");\n# ok", code.text)
        assertEquals(listOf("print", "\"", "a&b", "\"", "# ok"), code.spans.map { code.text.substring(it.start, it.end) })
        assertEquals(Syntax.Literal, code.spans.single { it.match }.syntax)
        assertEquals(Syntax.Comment, code.spans.last().syntax)
        assertTrue(body.visibleLinks().isEmpty())
    }

    @Test fun `large code blocks keep 25600 styled runs and excessive markup falls back to complete copyable code`() {
        val tokens = """<span class="k">if</span> <span class="mi">2</span> """.repeat(12_800)
        val source = "if 2 ".repeat(12_800)
        val code = MessageBody("<pre>$tokens\n</pre>").blocks.single() as Block.Code
        assertEquals(source, code.text)
        assertEquals(25_600, code.spans.size)
        assertEquals(CodeSpan(source.length - 2, source.length - 1, Syntax.Number), code.spans.last())
        val deep = "<span class=\"k\">".repeat(50) + "if" + "</span>".repeat(50)
        val body = MessageBody("<pre>$tokens<span class='k'>end</span></pre><pre>$deep</pre>")
        assertEquals(listOf(Block.Code("", source + "end"), Block.Code("", "if")), body.blocks)
    }

    @Test fun `inline styles preserve user IDs, link text, emoji, breaks and timestamps`() {
        val body = MessageBody("""<p><span class="user-mention" data-user-id="2">@Maya</span> <strong><a href="/relative">A &amp; B</a></strong><br>
<span class="emoji emoji-1f389">:tada:</span> <time datetime="2026-03-10T12:15:00Z">noon</time></p>""")
        val spans = (body.blocks.single() as Block.Paragraph).spans
        assertEquals(2L, spans.first().mention)
        assertTrue(spans.single { it.href == "/relative" }.bold)
        assertEquals(Instant.parse("2026-03-10T12:15:00Z"), spans.last().time)
        assertEquals("@Maya A & B\n🎉 noon", spans.joinToString("") { it.text })
    }

    @Test fun `ordered list offsets, nesting and table headers survive parsing`() {
        val body = MessageBody("""<ol start="4"><li>First<ul><li>Nested</li></ul></li><li>Second</li></ol>
            <table><thead><tr><th>Title</th></tr></thead><tbody><tr><td><code>abc</code></td></tr></tbody></table>""")
        assertEquals(listOf("4.", "5."), body.blocks.filterIsInstance<Block.Item>().map { it.marker })
        assertEquals("•", ((body.blocks.first() as Block.Item).body.last() as Block.Item).marker)
        val rows = (body.blocks.last() as Block.Table).rows
        assertTrue(rows.first().single().header)
        assertTrue(rows.last().single().spans.single().code)
    }
}
