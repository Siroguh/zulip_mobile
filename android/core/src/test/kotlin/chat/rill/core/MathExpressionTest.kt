package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class MathExpressionTest {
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

    @Test fun `unsupported or oversized math always retains the full source instead of partial notation`() {
        val source = "first\n```\nlast"
        for (invalid in listOf("<msup><mi>x</mi></msup>", "<mrow><mi>x</mi><unknown>+</unknown></mrow>",
            "<mover accent='true'><mi>x</mi><mo>⃗</mo></mover>", "<mrow>".repeat(18) + "<mn>1</mn>" + "</mrow>".repeat(18),
            "<mrow>" + "<mn>1</mn>".repeat(193) + "</mrow>", "<mfrac linethickness='0'><mn>1</mn><mn>2</mn></mfrac>")) {
            val math = expression(invalid, source, true).math!!
            assertNull(math.layout)
            assertEquals("````math\n$source\n````", math.markdown)
        }
    }
}
