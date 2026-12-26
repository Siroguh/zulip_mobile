package chat.zurill.android.workspace

import chat.zurill.core.*
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class KaTeXInputTest {
    @Test fun `advanced drafts and annotations qualify while native equations keep their layout`() {
        val fixture = File("../../shared/fixtures/math-katex.md").readText()
        val paragraphs = MessageBody(localMarkdown(fixture)).blocks.filterIsInstance<Block.Paragraph>()
        val formulas = paragraphs.flatMap { p -> p.spans.mapNotNull { it.math } }
        assertEquals(4, formulas.size)
        assertTrue(formulas.all { it.canUseKaTeX() })
        val simple = MessageBody(localMarkdown("```math\n\\frac{x}{y}\n```"))
        val native = (simple.blocks.single() as Block.Paragraph).spans.single().math!!
        assertNotNull(native.layout)
        assertFalse(native.canUseKaTeX())
    }

    @Test fun `reject external content macros oversized grids malformed groups and excessive input before creating a WebView`() {
        for (tex in listOf("", " ", "x".padEnd(32_769), "x".repeat(8193), "x\u0000y", "\\frac{x}{y", "}x{", "{".repeat(25) + "x" + "}".repeat(25),
            "\\sqrt ".repeat(25) + "x", "\\left(".repeat(25) + "x" + "\\right)".repeat(25), "\\sqrt[".repeat(65) + "x",
            "\\alpha ".repeat(2049), "a&".repeat(128), "a\\\\".repeat(128), "\\unknown{x}", "\\tag{A}", "\\htmlStyle{color:red}{x}",
            "\\href{https://example.invalid}{x}", "\\url{file:///x}", "\\includegraphics{x}", "\\def\\a{\\a}\\a", "\\gdef\\a{b}",
            "\\begin{alignedat}{999999999}x\\end{alignedat}", "\\begin {array}{ll}a&b\\end{array}", "\\rule{999em}{1em}",
            "\\begin{matrix}x\\\\[-999em]y\\end{matrix}", "x\\\\[50pt]y")) {
            val math = MathExpression(tex, true, null)
            assertFalse(math.canUseKaTeX())
            assertEquals(tex, math.source)
        }
    }

    @Test fun `large KaTeX matrices can use the full row and cell budgets with explicit gaps`() {
        val row = List(16) { "x" }.joinToString("&")
        val grid = List(128) { row }.joinToString("\\\\[1pt]")
        val tex = "\\begin{pmatrix}$grid\\end{pmatrix}"
        assertTrue(MathExpression(tex.padEnd(32_768), true, null).canUseKaTeX())
        assertFalse(MathExpression(tex.replaceFirst("x", "x&y"), true, null).canUseKaTeX())
        val wide = List(32) { List(32) { "\\alpha" }.joinToString("&") }.joinToString("\\\\")
        assertTrue(MathExpression("\\begin{bmatrix}$wide\\end{bmatrix}", true, null).canUseKaTeX())
    }

    @Test fun `only the fixed main document and its exact bundled font data can load`() {
        val assets = File("src/main/assets")
        val version = File("../gradle/libs.versions.toml").readLines().single { it.startsWith("katex = ") }.substringAfter('"').substringBefore('"')
        val bundle = EquationPage { assets.resolve(it).readBytes() }
        assertEquals(EquationPage.Resource.DOCUMENT, bundle.resource(true, EquationPage.ORIGIN))
        assertEquals(EquationPage.Resource.BLOCK, bundle.resource(false, EquationPage.ORIGIN))
        for (url in listOf(EquationPage.ORIGIN + "other", "https://example.invalid/", "file:///x", "content://x",
            "data:text/html;charset=utf-8;base64,QQ==", "data:font/woff2;base64,QQ==")) {
            assertEquals(EquationPage.Resource.BLOCK, bundle.resource(true, url))
            assertEquals(EquationPage.Resource.BLOCK, bundle.resource(false, url))
        }
        val page = bundle.html.decodeToString()
        assertTrue(page.contains("trust: false"))
        assertTrue(page.contains("maxExpand: 400, maxSize: 8"))
        assertTrue(page.contains("++count > 16000"))
        val css = page.substringAfter("<style>").substringBefore("</style>")
        assertTrue(css.contains("content:\"$version\""))
        assertTrue(page.substringAfter("<script nonce=\"bundled\">").substringBefore("</script>").contains(version))
        val fonts = Regex("""url\((data:font/woff2;base64,[^)]+)\)""").findAll(css).map { it.groupValues[1] }.toList()
        assertEquals(20, fonts.size)
        for (url in fonts) {
            assertEquals(EquationPage.Resource.FONT, bundle.resource(false, url))
            assertEquals(EquationPage.Resource.BLOCK, bundle.resource(true, url))
        }
        assertFalse(Regex("url\\((?!data:font/woff2;)").containsMatchIn(css))
    }
}
