package chat.zurill.android.workspace

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class BodyLayoutTest {
    private val host = "demo.example.org"
    private fun layout(blocks: List<Block>) = bodyLayout(blocks, readOnly = false, images = true)

    @Test fun `300 separate demo links produce 600 independently scrollable rows in original order`() {
        val directory = "/user_uploads/1/demo/design/"
        val html = (0 until 300).joinToString("") {
            """<p><a href="https://$host${directory}poster$it.png">poster$it.png</a></p>"""
        }
        val body = MessageBody(html)
        val result = layout(body.liveBlocks(host))
        assertTrue(result.paged)
        assertEquals(600, result.rows.size)
        for (i in 0 until 300) {
            val label = (result.rows[2 * i] as Block.Paragraph).spans.single()
            val image = (result.rows[2 * i + 1] as Block.ImagePreview).image
            assertEquals("poster$i.png", label.text)
            assertEquals("https://$host$directory${label.text}", label.href)
            assertEquals(directory + label.text, image.original)
        }
        assertEquals(body.blocks, bodyLayout(result.rows, readOnly = false, images = false).rows)
    }

    @Test fun `legacy images are separate from selectable text and hidden previews leave no empty rows`() {
        val spans = List(300) { Run("file$it", image = InlineImage("/user_uploads/1/a/$it.png", "", null)) }
        val paragraph = Block.Paragraph(spans)
        val result = layout(listOf(paragraph))
        assertTrue(result.paged)
        assertSame(paragraph, result.rows.first())
        assertEquals(spans.map { it.image }, result.rows.drop(1).map { (it as Block.ImagePreview).image })
        val local = bodyLayout(result.rows, readOnly = true, images = false)
        assertFalse(local.paged)
        assertEquals(listOf(paragraph), local.rows)
        val saved = bodyLayout(result.rows, readOnly = true, images = true)
        assertEquals(result.rows, saved.rows)
    }

    @Test fun `100 diagrams keep distinct row positions even with identical source`() {
        val html = """<div class="codehilite" data-code-language="mermaid"><pre><code>graph TD; A--&gt;B</code></pre></div>"""
        val diagrams = MessageBody(html.repeat(100)).blocks
        val result = layout(diagrams)
        assertTrue(result.paged)
        assertEquals(100, result.rows.size)
        assertTrue(result.rows.all { it is Block.Code && it.showDiagram })
        assertFalse(layout(diagrams.take(32)).paged)
        assertTrue(layout(diagrams.take(33)).paged)
    }

    @Test fun `256 equations in one heading are bounded without losing formatted runs or fallback text`() {
        val lesson = (1..257).joinToString("<b> + </b>") {
            """<span class="katex"><math><semantics><mi>x</mi><annotation encoding="application/x-tex">x_$it</annotation></semantics></math></span>"""
        }
        val blocks = MessageBody("<h2><a href='https://example.org'>Lesson</a> $lesson</h2>").blocks
        val original = blocks.single() as Block.Paragraph
        assertEquals(256, original.spans.count { it.math != null })
        val result = layout(blocks)
        assertTrue(result.paged && result.hasMath)
        val rows = result.rows.map { it as Block.Paragraph }
        assertTrue(rows.all { it.heading == 2 && it.spans.count { span -> span.math != null } in 1..4 })
        assertEquals(original.spans, rows.flatMap { it.spans })
        assertEquals("x_257", rows.last().spans.last().text)
    }

    @Test fun `nested bodies scroll at their own level without flattening quotes markers or spoilers`() {
        val paragraphs = List(256) { Block.Paragraph(listOf(Run("line $it", math = MathExpression("x", true, null)))) }
        val quote = Block.Quote(paragraphs)
        val item = Block.Item("7.", listOf(quote))
        val spoiler = Block.Spoiler("Reveal", listOf(item))
        val outer = layout(listOf(spoiler))
        assertFalse(outer.paged || outer.hasMath)
        assertSame(spoiler, outer.rows.single())
        assertSame(item, layout(spoiler.body).rows.single())
        assertSame(quote, layout(item.body).rows.single())
        val inner = layout(quote.body)
        assertTrue(inner.paged && inner.hasMath)
        assertEquals(paragraphs, inner.rows)
    }

    @Test fun `short quoted lists share the outer budget while closed spoilers do not`() {
        val links = List(15) { Block.Paragraph(listOf(Run("poster$it.png"))) }
        val groups = List(20) { Block.Item("${it + 1}.", listOf(Block.Quote(links))) }
        assertFalse(layout(links).paged)
        val result = layout(groups)
        assertTrue(result.paged)
        assertEquals(groups, result.rows)
        assertFalse(layout(groups.map { Block.Spoiler("Reveal", it.body) }).paged)
    }
}
