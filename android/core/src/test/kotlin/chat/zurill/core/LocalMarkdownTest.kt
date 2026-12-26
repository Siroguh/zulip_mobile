package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class LocalMarkdownTest {
    private fun review(source: String) = MessageBody(localMarkdown(source, imagePreviews = false))

    @Test fun `nested styles can start or end together and stop at the right character`() {
        val both = Run("both", bold = true, italic = true)
        val bold = Run("bold", bold = true)
        val italic = Run("italic", italic = true)
        val editor = Selection("both", 0, 4).format(Format.Bold).format(Format.Italic)
        assertEquals(listOf(both), review(editor.text).previewRuns)
        for ((source, expected) in listOf(
            "**bold *both***" to listOf(bold, both),
            "*italic **both***" to listOf(italic, both),
            "***both* bold**" to listOf(both, bold),
            "***both** italic*" to listOf(both, italic),
            "**bold *~~both~~* bold** plain" to listOf(bold, both.copy(strike = true), bold, Run("plain")),
            "~~***both***~~" to listOf(both.copy(strike = true)),
        )) assertEquals(expected, review(source).previewRuns.filterNot { it.text.isBlank() })
    }

    @Test fun `review styles preserve code links and mention identities without enabling images or raw HTML`() {
        val source = "**See `*literal*` @**Alex|2** [photo](/user_uploads/1/a/p.png) *<img src=x>***"
        val body = review(source)
        val runs = body.previewRuns
        assertEquals("See *literal* @Alex photo <img src=x>", body.preview)
        assertTrue(runs.single { it.code }.bold)
        assertTrue(runs.single { it.mention == 2L }.bold)
        assertTrue(runs.single { it.href == "/user_uploads/1/a/p.png" }.bold)
        assertTrue(runs.none { it.image != null })
        assertEquals(Run("<img src=x>", bold = true, italic = true), runs.last())
        assertEquals("*literal* **unfinished", review("\\*literal\\* **unfinished").preview)
        assertEquals("**wrong*", review("**wrong*").preview)
    }

    @Test fun `quoted paragraphs share one bar and keep line breaks with either quote syntax`() {
        val expected = listOf(
            Block.Quote(listOf(
                Block.Paragraph(listOf(Run("first"), Run("\n"), Run("line", italic = true))),
                Block.Paragraph(listOf(Run("second", bold = true, italic = true))),
            )),
            Block.Rule,
            Block.Paragraph(listOf(Run("after"))),
        )
        for (quote in listOf(
            "> first\n> *line*\n>\n> ***second***",
            "> first\n> *line*\n\n> ***second***",
            "```quote\nfirst\n*line*\n\n***second***\n```",
        )) {
            val source = "$quote\n---\nafter\n".replace("\n", "\r\n")
            val snippet = SavedText.Snippet(1, source, "Quote")
            val body = review(snippet.text)
            assertEquals(expected, body.blocks)
            assertEquals("first line second after", body.preview)
            val compact = body.blocks.summaryRuns(showStructure = true)
            assertEquals("│ first line │ second ——— after", compact.joinToString("") { it.text })
            assertTrue(compact.single { it.text == "second" }.let { it.bold && it.italic })
            assertEquals(source, Selection("", 0).insertSnippet(snippet.text).text)
        }
    }

    @Test fun `section breaks interrupt lists but leave table dividers and code literal`() {
        val body = review("- item\n- - -\n  ****  \n___\n| A | B |\n| --- | --- |\n| 1 | 2 |\n`---`\na---b\n--")
        assertTrue(body.blocks.first() is Block.Item)
        assertEquals(List(3) { Block.Rule }, body.blocks.subList(1, 4))
        assertTrue(body.blocks[4] is Block.Table)
        assertEquals("item A B 1 2 --- a---b --", body.preview)
        assertEquals("---", body.previewRuns.single { it.code }.text)
    }

    @Test fun `quoted fences preserve code and omit hidden paragraphs from compact reviews`() {
        val source = "before\n***\n```\n---\n**literal**\n```\n```spoiler Details\nsecret\n```"
        val body = review(Selection(source, 0, source.length).format(Format.Quote).text)
        val blocks = (body.blocks.single() as Block.Quote).body
        assertEquals(Block.Rule, blocks[1])
        assertEquals("---\n**literal**", (blocks[2] as Block.Code).text)
        assertEquals("Details", (blocks.last() as Block.Spoiler).header)
        assertEquals("before --- **literal** Details", body.preview)
        assertFalse(body.blocks.summaryRuns(showStructure = true).any { "secret" in it.text })
    }

    @Test fun `excessive nesting retains readable text`() {
        val source = "> ".repeat(200) + "***a ".repeat(100) + "center" + " z***".repeat(100)
        val text = review(source).preview
        assertTrue("center" in text)
        assertEquals(100, text.count { it == 'a' })
        assertEquals(100, text.count { it == 'z' })
    }
}
