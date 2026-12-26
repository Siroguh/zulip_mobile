package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class PipeTableTest {
    private val header = "Año | Ventas de diciembre (semana)"
    private val data = "2030 | 1.234,56 €\n2031 | 2.345,67 €"
    private val ruled = "$header\n--- | ---\n$data"
    private val plain = "$header\n$data"

    @Test fun `plain fences and indented blocks with and without a rule have the same grid as Markdown and HTML`() {
        val html = "<table><thead><tr><th>Año</th><th>Ventas de diciembre (semana)</th></tr></thead>" +
            "<tbody><tr><td>2030</td><td>1.234,56 €</td></tr><tr><td>2031</td><td>2.345,67 €</td></tr></tbody></table>"
        val native = MessageBody(html).blocks.single() as Block.Table
        assertEquals(native, MessageBody(localMarkdown(ruled)).blocks.single())
        for (text in listOf(plain, ruled)) {
            for (rendered in listOf(
                "<pre><code>$text\n</code></pre>",
                "<div class='codehilite'><pre><span></span><code>$text\n</code></pre></div>",
                localMarkdown("```\n$text\n```"), localMarkdown("~~~text\n$text\n~~~"),
                localMarkdown(text.prependIndent("    ")), localMarkdown(text.prependIndent("\t")),
            )) {
                val code = MessageBody(rendered).blocks.single() as Block.Code
                assertEquals(native, code.pipeTable())
                assertEquals(text, code.text)
            }
        }
    }

    @Test fun `short label pairs and framed words retain the original whitespace in the code view`() {
        val source = "\n  uno  | uno2  \r\n  dos  | dos2   \n"
        val code = Block.Code("Text only", source)
        val table = requireNotNull(code.pipeTable())
        assertEquals(listOf(listOf("uno", "uno2"), listOf("dos", "dos2")), table.export { it.text }.rows)
        assertEquals(source, code.text)
        assertNotNull(Block.Code("", "|alpha|beta|\n|blue|red|").pipeTable())
        assertNotNull(Block.Code("", "Name | City\nAlex | Oslo").pipeTable())
        assertTrue(MessageBody(localMarkdown(plain)).blocks.all { it is Block.Paragraph })
    }

    @Test fun `the optional grid keeps alignment and escapes but never activates code as markup or links`() {
        val source = "| Item | Note | Count | Blank |\n| :--- | :----: | ---: | --- |\n" +
            "| **A** | a\\|b\\\\c | 42 | |\n| <b>x</b> | [link](/user_uploads/1/a/p.png) | -2 | |"
        val code = MessageBody(localMarkdown("```\n$source\n```")).blocks.single() as Block.Code
        val table = requireNotNull(code.pipeTable())
        assertEquals(listOf(TableAlignment.Left, TableAlignment.Center, TableAlignment.Right, TableAlignment.Default), table.alignments)
        assertEquals(listOf("**A**", "a|b\\c", "42", ""), table.export { it.text }.rows[1])
        assertEquals(listOf("<b>x</b>", "[link](/user_uploads/1/a/p.png)", "-2", ""), table.export { it.text }.rows.last())
        assertTrue(table.rows.flatten().flatMap { it.spans }.all { it == Run(it.text) })
        assertEquals(source, code.text)
        val native = MessageBody(localMarkdown(source)).blocks.single() as Block.Table
        assertTrue(native.rows[1][0].spans.single().bold)
        assertEquals("/user_uploads/1/a/p.png", native.rows.last()[1].spans.single().image?.original)
    }

    @Test fun `search hits keep their offsets through escaped pipes indentation and split text`() {
        val html = "<pre><code>  A | B\n  ---|---:\n  a\\<span class='highlight'>|</span>b | " +
            "🚀 <span class='highlight'>R&amp;D</span>  \n</code></pre>"
        val code = MessageBody(html).blocks.single() as Block.Code
        val row = requireNotNull(code.pipeTable()).rows.last()
        assertEquals(listOf(Run("a"), Run("|", highlight = true), Run("b")), row.first().spans)
        assertEquals(listOf(Run("🚀 "), Run("R&D", highlight = true)), row.last().spans)
        assertEquals(listOf("|", "R&D"), code.spans.map { code.text.substring(it.start, it.end) })
    }

    @Test fun `programming languages highlighted syntax commands and prose stay code`() {
        for (tag in listOf("bash", "kotlin", "mermaid", "python", "custom")) {
            val code = MessageBody(localMarkdown("```$tag\n$ruled\n```")).blocks.single() as Block.Code
            assertNull(code.pipeTable())
        }
        val inherited = MessageBody(localMarkdown("```\n$plain\n```", defaultCode = "sh")).blocks.single() as Block.Code
        assertNull(inherited.pipeTable())
        val nested = MessageBody("<div class='codehilite'><pre data-code-language='Bash'>$ruled</pre></div>")
        assertNull((nested.blocks.single() as Block.Code).pipeTable())
        assertNull(Block.Code("", ruled, listOf(CodeSpan(0, 3, Syntax.Keyword))).pipeTable())
        for (source in listOf(
            "cat a | sort\ncat b | uniq", "ls | sort\nps | head", "echo 1 | wc -l\necho 2 | wc -l",
            "a | b\nc | d", "x = a | b\ny = c | d", "foo|bar2\nbaz|qux2", "a || b\nc || d",
            "Here is one | or the other\nI prefer | the first one", "red | blue\nleft | right",
            "intro\n$ruled", "$ruled\nend", "A | B", "$header\n---|---", "$header\n\n$data",
            "| A | B |\n| -- | -- |\n| 1 | 2 |", "$ruled\nextra | 3 | 4", "$ruled\n---|---",
        )) assertNull(source, Block.Code("", source).pipeTable())
    }

    @Test fun `excessive tables fall back as a whole`() {
        fun grid(columns: Int, rows: Int) = List(rows) { i ->
            List(columns) { if (i == 0) "Title" else "42" }.joinToString(" | ")
        }.joinToString("\n")
        assertNotNull(Block.Code("", grid(4, 64)).pipeTable())
        for (source in listOf(grid(2, 65), grid(13, 2), grid(5, 52), "$ruled\n1 | ${"x".repeat(257)}", " ".repeat(16_384) + plain)) {
            val code = Block.Code("", source)
            assertNull(code.pipeTable())
            assertEquals(source, code.text)
        }
    }
}
