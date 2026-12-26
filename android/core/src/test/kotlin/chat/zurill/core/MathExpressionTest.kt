package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class MathExpressionTest {
    @Test fun `KaTeX paste uses a single annotation with reversible plain text and safe block fences`() {
        val html = """<span class="katex"><span class="katex-mathml"><math><semantics><mi>x</mi><annotation encoding="application/x-tex">x^2</annotation></semantics></math></span><span class="katex-html" aria-hidden="true">x2</span></span>"""
        val selection = Selection("See old!", 4, 7)
        val paste = selection.pasteFormula("<meta charset=utf-8><p>$html</p>", "x2")!!
        assertEquals(Selection("See \$\$x^2\$\$!", 11), paste.current)
        assertEquals(Selection("See x2!", 6), paste.plain)
        val block = selection.pasteFormula("<span class='katex-display'>$html</span>", "x2")!!
        assertEquals("See \n```math\nx^2\n```\n!", block.current.text)
        val ticks = html.replace("x^2", "x\n```\ny")
        assertEquals("See \n````math\nx\n```\ny\n````\n!", selection.pasteFormula(ticks, "xy")!!.current.text)
        val long = "a".repeat(32_768)
        assertEquals("See \$\$$long\$\$!", selection.pasteFormula(html.replace("x^2", long), "x2")!!.current.text)
        for (mixed in listOf("also $html", "$html<img src='image'>", "$html$html", html.replace("x-tex", "xml"),
            html.replace("x^2", long + "a"), html.replace("x^2", " "))) assertNull(selection.pasteFormula(mixed, "x2"))
        for (prefix in listOf("`", "```mermaid\n", "[label](", "\\")) assertNull(Selection(prefix, prefix.length).pasteFormula(html, "x2"))
    }

    @Test fun `math toggles one line inline and keeps the selected body of a displayed formula`() {
        val inline = Selection("🚀 O(n^2)!", 3, 9)
        val wrapped = inline.format(Format.Math)
        assertEquals(Selection("🚀 \$\$O(n^2)\$\$!", 5, 11), wrapped)
        assertEquals(inline, wrapped.format(Format.Math))
        assertEquals(Selection("```math\n\n```\n", 8), Selection("", 0).format(Format.Math))
        val lines = Selection("a+b\nc=d\n", 0, 7)
        assertEquals(lines, lines.format(Format.Math).format(Format.Math))
        assertEquals(Selection("x\n", 0, 1), Selection("~~~ math\nx\n~~~\n", 9, 10).format(Format.Math))
    }

    private fun expression(layout: String, source: String, display: Boolean = false): Run {
        val mode = if (display) "display=\"block\"" else ""
        val html = """<p>Formula: <span class="katex"><span class="katex-mathml"><math $mode>
            <semantics>$layout<annotation encoding="application/x-tex">$source</annotation></semantics></math></span>
            <span class="katex-html" aria-hidden="true">duplicate</span></span></p>"""
        val body = MessageBody(html)
        assertFalse(body.preview.contains("duplicate"))
        return (body.blocks.single() as Block.Paragraph).spans.last()
    }

    @Test fun `inline and display math preserve exact TeX with one bounded presentation tree`() {
        val row = expression("<mrow><mi>r</mi><mo>=</mo><msqrt><mn>2</mn></msqrt></mrow>", "r=\\sqrt{2}")
        val math = requireNotNull(row.math)
        assertEquals("r=\\sqrt{2}", row.text)
        assertEquals("\$\$r=\\sqrt{2}\$\$", math.markdown)
        assertTrue((math.layout as MathNode.Row).items.last() is MathNode.Radical)
        val source = "\\frac{x^2}{y_1}  +  2"
        val display = expression("<mrow><mfrac><msup><mi>x</mi><mn>2</mn></msup><msub><mi>y</mi><mn>1</mn></msub></mfrac><mo>+</mo><mn>2</mn></mrow>", source, true).math!!
        assertEquals("```math\n$source\n```", display.markdown)
        val fraction = (display.layout as MathNode.Row).items.first() as MathNode.Fraction
        assertNotNull((fraction.top as MathNode.Scripts).sup)
        assertNotNull((fraction.bottom as MathNode.Scripts).sub)
    }

    @Test fun `a long lesson keeps 256 native formulas and the remaining source without hidden duplicates`() {
        val html = (1..257).joinToString("") { localMath("x_$it", display = false) }
        val spans = (MessageBody("<p>$html</p>").blocks.single() as Block.Paragraph).spans
        assertEquals((1..257).map { "x_$it" }, spans.map { it.text })
        assertEquals(256, spans.count { it.math?.layout != null })
        assertNull(spans.last().math)
    }

    @Test fun `large local grids honor independent side cell and TeX limits`() {
        fun grid(rows: Int, columns: Int, length: Int = 0): MathNode? {
            val row = List(columns) { "x" }.joinToString(" & ")
            val cells = List(rows) { row }.joinToString(" \\\\ ")
            val source = "\\begin{bmatrix}$cells\\end{bmatrix}".padEnd(length)
            val math = (MessageBody(localMath(source, true)).blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(source, math.source)
            return math.layout
        }
        val matrix = grid(32, 32, 32_768) as MathNode.Matrix
        assertEquals(MatrixFence.Square, matrix.fence)
        assertEquals(List(32) { 32 }, matrix.rows.map { it.size })
        assertNotNull(grid(64, 16))
        assertNotNull(grid(16, 64))
        assertNull(grid(65, 1))
        assertNull(grid(1, 65))
        assertNull(grid(33, 32))
        assertNull(grid(1, 1, 32_769))
    }

    @Test fun `long serial and recursive inputs stop before unbounded local MathML expansion`() {
        for (source in listOf("x".repeat(32_768), "\\sqrt{".repeat(3000) + "x" + "}".repeat(3000))) {
            val html = localMath(source, true)
            assertFalse("<mrow>" in html)
            val math = (MessageBody(html).blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(MathExpression(source, true, null), math)
        }
    }

    @Test fun `double struck letters and digits preserve Unicode exceptions and reject unsupported variants`() {
        val glyph = expression("<mi mathvariant='double-struck'>ACHNPQRZaz09</mi>", "\\mathbb{ACHNPQRZaz09}").math!!.layout
        assertEquals("𝔸ℂℍℕℙℚℝℤ𝕒𝕫𝟘𝟡", (glyph as MathNode.Glyph).text)
        assertNull(expression("<mi mathvariant='double-struck'>?</mi>", "\\mathbb{?}").math!!.layout)
        val single = """<span class="katex"><math><semantics><mi mathvariant="double-struck">R</mi><annotation encoding="application/x-tex">\mathbb{R}</annotation></semantics></math></span>"""
        assertEquals("\$\$\\mathbb{R}\$\$", Selection("", 0).pasteFormula(single, "R")!!.current.text)
    }

    @Test fun `row gaps and stretchy delimiters survive simplified server presentation without intercepting arrows`() {
        val table = "<mtable><mtr><mtd><mi>a</mi></mtd></mtr><mtr><mtd><mi>b</mi></mtd></mtr></mtable>"
        val plain = """\begin{matrix}a\\b\end{matrix}"""
        assertTrue(expression(table, plain, true).math!!.layout is MathNode.Matrix)
        val spaced = """\begin{matrix}a\\[6pt]b\end{matrix}"""
        assertEquals(MathExpression(spaced, true, null), expression(table, spaced, true).math)
        val paired = """\left(\frac{x}{y}\right)"""
        val row = "<mrow><mo>(</mo><mfrac><mi>x</mi><mi>y</mi></mfrac><mo>)</mo></mrow>"
        assertEquals(MathExpression(paired, false, null), expression(row, paired).math)
        assertNotNull(expression("<mo>→</mo>", "\\rightarrow").math!!.layout)
    }

    @Test fun `local matrices retain their delimiters inside other expressions and keep exact source on fallback`() {
        fun math(source: String): MathExpression {
            val html = localMath(source, true)
            val math = (MessageBody(html).blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(source, math.source)
            return math
        }
        for (fence in MatrixFence.entries) {
            val type = fence.environment
            val formula = math("\\begin{$type}a & b \\\\\n c & \\sqrt{2}\\end{$type}^2")
            val matrix = (formula.layout as MathNode.Scripts).base as MathNode.Matrix
            assertEquals(fence, matrix.fence)
            assertTrue(matrix.rows.last().last() is MathNode.Radical)
        }
        for (source in listOf("\\begin{pmatrix}a\\end{bmatrix}", "\\begin{matrix}x&y\\\\z\\end{matrix}",
            "\\begin{bmatrix}x & \\unknown{2}\\end{bmatrix}", "\\begin{matrix}a\\\\[1em]b\\end{matrix}",
            "\\begin{vmatrix}a&b", "\\begin{cases}a&b&c\\end{cases}")) assertNull(math(source).layout)
    }

    @Test fun `aligned local equations allow independent pairs and continuations only in supported environments`() {
        fun math(source: String, display: Boolean = true): MathNode? {
            val body = MessageBody(localMath(source, display))
            val formula = (body.blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(source, formula.source)
            return formula.layout
        }
        val source = """\begin{aligned}x&=1 &a+b&=3\\&=y &b&=3-a\\ \end{aligned}"""
        val grid = math(source, display = false) as MathNode.Aligned
        assertEquals(listOf(4, 4), grid.rows.map { it.size })
        assertEquals(MathNode.Row(emptyList()), grid.rows.last().first())
        val block = source.replace("aligned", "align*")
        assertEquals(grid, math(block))
        assertNull(math(block, display = false))
        assertEquals(listOf("(1)", "(2)"), (math(source.replace("aligned", "align")) as MathNode.Aligned).labels)
        for (invalid in listOf("a+$block", "$block+2", source.replace("aligned", "alignat"),
            source.replace("{aligned}x", "{aligned}[t]x"), source.replace(" &b&=3-a", ""),
            source.replace("=1", "\\unknown"), source.replace("&=y", "&"), source.replace("&=1", ""),
            """\begin{aligned}x&=2\\[2em]y&=3\end{aligned}""")) assertNull(math(invalid))
    }

    @Test fun `equation labels belong to one display and unsupported tags keep the original source`() {
        fun math(source: String, display: Boolean = true): MathNode? {
            val formula = (MessageBody(localMath(source, display)).blocks.single() as Block.Paragraph).spans.single().math!!
            assertEquals(source, formula.source)
            return formula.layout
        }
        val line = """\begin{equation}x=2\end{equation}"""
        val grid = math(line) as MathNode.Aligned
        assertEquals(listOf("(1)"), grid.labels)
        assertEquals(1, grid.rows.single().size)
        assertNull(math(line, false))
        assertEquals(emptyList<String>(), (math(line.replace("equation", "equation*")) as MathNode.Aligned).labels)
        val gather = """\begin{gather}x=1\tag*{A.3}\\y=2\nonumber\\z=3\end{gather}"""
        assertEquals(listOf("A.3", "", "(1)"), (math(gather) as MathNode.Aligned).labels)
        assertTrue(math("""\begin{gathered}x=1\\y=2\end{gathered}""", false) is MathNode.Aligned)
        for (invalid in listOf(gather.replace("A.3", "\\alpha"), gather.replace("x=1", "x&=1"),
            line.replace("x=2", "x=2\\\\y=1"), line.replace("x=2", "x=2\\tag{A}\\tag{B}"),
            line.replace("x=2", "x=2\\notag+3"))) assertNull(math(invalid))
    }

    @Test fun `aligned tables reject malformed numbering spans rules and incompatible spacing or styles`() {
        val cell = """<mtd><mstyle scriptlevel="0" displaystyle="true"><mi>x</mi></mstyle></mtd>"""
        val table = """<mtable rowspacing="0.25em" columnalign="right left" columnspacing="0em"><mtr>$cell$cell</mtr></mtable>"""
        assertTrue(expression(table, "original", true).math!!.layout is MathNode.Aligned)
        for (invalid in listOf(table.replace("right left", "left right"), table.replace("0em", "1em"),
            table.replace("0.25em", "0.1em"), table.replace("true", "false"), table.replace("<mtd>", "<mtd rowspan='2'>"),
            table.replace("</mtr>", "<mtd class='mml-eqn-num'></mtd></mtr>"), table.replace("<mtable ", "<mtable frame='solid' "),
            "<mrow><mo fence='true'>(</mo>$table<mo fence='true'>)</mo></mrow>")) {
            val math = expression(invalid, "original", true).math!!
            assertNull(math.layout)
            assertEquals("original", math.source)
        }
    }

    @Test fun `unsupported table structures or excessive dimensions fall back as a whole`() {
        val cell = "<mtd><mi>x</mi></mtd>"
        val row = "<mtr>$cell</mtr>"
        val table = "<mtable>$row</mtable>"
        for (invalid in listOf(table.replace("<mtd>", "<mtd columnspan='2'>"), table.replace("<mtable>", "<mtable columnlines='solid'>"),
            table.replace("<mtable>", "<mtable columnalign='right'>"), table.replace("<mi>x</mi>", "<mstyle scriptlevel='1'><mi>x</mi></mstyle>"),
            "<mtable>$row<mtr>$cell$cell</mtr></mtable>", "<mtable>${row.repeat(65)}</mtable>",
            "<mtable>${("<mtr>${cell.repeat(33)}</mtr>").repeat(32)}</mtable>", "<mtable>−$row</mtable>",
            "<mrow><mo fence='true'>[</mo>$table<mo fence='true'>)</mo></mrow>",
            "<mrow><mo fence='true'>[</mo>${table.replace("<mi>x</mi>", "<invalid/>")}<mo fence='true'>]</mo></mrow>")) {
            val formula = expression(invalid, "original", true).math!!
            assertNull(formula.layout)
            assertEquals("original", formula.source)
        }
    }

    @Test fun `unsupported or oversized math always retains the full source instead of partial notation`() {
        val source = "first\n```\nlast"
        val large = expression("<mrow>" + "<mn>1</mn>".repeat(4095) + "</mrow>", "1".repeat(4095)).math!!
        assertEquals(4095, (large.layout as MathNode.Row).items.size)
        for (invalid in listOf("<msup><mi>x</mi></msup>", "<mrow><mi>x</mi><unknown>+</unknown></mrow>",
            "<mover accent='true'><mi>x</mi><mo>⃗</mo></mover>", "<mrow>".repeat(18) + "<mn>1</mn>" + "</mrow>".repeat(18),
            "<mrow>" + "<mn>1</mn>".repeat(4096) + "</mrow>", "<mi>${"x".repeat(8193)}</mi>",
            "<mfrac linethickness='0'><mn>1</mn><mn>2</mn></mfrac>")) {
            val math = expression(invalid, source, true).math!!
            assertNull(math.layout)
            assertEquals("````math\n$source\n````", math.markdown)
        }
    }
}
