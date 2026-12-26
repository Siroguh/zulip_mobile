@file:OptIn(com.makeramen.merfolk.core.MerfolkInternal::class, com.makeramen.merfolk.core.MerfolkPreview::class)

package chat.zurill.android.workspace

import com.makeramen.merfolk.core.*
import java.util.concurrent.CancellationException
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element

class MerfolkDiagramTest {
    private fun parse(source: String) = merfolkScene(source, TestTextMeasurer()) { false }

    private fun xml(svg: String): Element = DocumentBuilderFactory.newInstance()
        .newDocumentBuilder().parse(svg.byteInputStream()).documentElement

    @Test fun `an authored xy init keeps dimensions series color and decimal labels in both themes`() {
        val source = """
            %%{init: {"xyChart":{"showDataLabel":true,"width":720,"height":390},"themeVariables":{"xyChart":{"plotColorPalette":"#349ABC"}}}}%%
            xychart-beta
            title "Importes"
            x-axis ["Enero", "Febrero"]
            y-axis "Total (€)" 0 --> 20
            bar [12.93, 15.47]
        """.trimIndent()
        val scene = requireNotNull(parse(source))
        assertEquals(720.0, scene.width, 0.0)
        assertEquals(390.0, scene.height, 0.0)
        for (theme in listOf(scene.dark, scene.light)) {
            val svg = MerfolkSvg(scene, theme).export()
            assertTrue(svg.contains("#349abc", ignoreCase = true))
            val labels = xml(svg).textContent
            for (label in listOf("Importes", "Enero", "Febrero", "Total (€)", "12.93", "15.47")) {
                assertTrue(label, labels.contains(label))
            }
        }
    }

    @Test fun `the same engine lays out charts and graphs and exports both palettes`() {
        for (source in listOf(
            "xychart-beta\ntitle \"Series\"\nx-axis [A,B]\nbar [1,2]\nline [2,1]",
            "flowchart TD\nA[Start] --> B{Ready?}\nB -->|Yes| C[Done]",
            "sequenceDiagram\nAlice->>Bob: Ping\nBob-->>Alice: Pong",
            "pie title Fruit\n\"Apples\" : 6\n\"Oranges\" : 4",
        )) {
            val scene = requireNotNull(parse(source))
            val light = MerfolkSvg(scene, scene.light).export()
            val dark = MerfolkSvg(scene, scene.dark).export()
            assertNotEquals(light, dark)
            for (svg in listOf(light, dark)) {
                val root = xml(svg)
                assertEquals(scene.width.toString(), root.getAttribute("width"))
                assertEquals(scene.height.toString(), root.getAttribute("height"))
                assertEquals("0 0 ${scene.width} ${scene.height}", root.getAttribute("viewBox"))
                assertTrue(root.getElementsByTagName("text").length > 0)
                assertEquals(0, root.getElementsByTagName("image").length)
            }
        }
    }

    @Test fun `bad syntax empty diagrams and native limits fall through without partial output`() {
        assertNull(parse("  \n "))
        assertNull(parse("unknownDiagram\nA --> B"))
        assertNull(parse("xychart-beta\nbar [1,2]\nbar [3,"))
        assertNull(parse("flowchart LR\nA --> B[unfinished"))
        assertNull(parse("flowchart LR\nA[\"${"x".repeat(2_001)}\"] --> B"))
        assertNull(parse("flowchart LR\nA --> B\n%% " + "x".repeat(50_000)))
        // A valid 506-edge graph for Pele, over Merfolk's 500-edge limit.
        val sources = (0..22).joinToString(" & ") { "A$it" }
        val targets = (0..21).joinToString(" & ") { "B$it" }
        val graph = "flowchart LR\n$sources --> $targets"
        assertTrue(Merfolk().parse(graph, ParseMode.STRICT).diagnostics.any { it.code == DiagnosticCode.TOO_MANY_EDGES })
        assertNull(parse(graph))
    }

    @Test fun `source links and tooltips never become SVG content`() {
        val source = "flowchart LR\nA[Start] --> B[Done]\nclick A \"https://example.invalid/path\" \"Hidden tooltip\""
        val drawing = requireNotNull(parse(source))
        val svg = MerfolkSvg(drawing, drawing.light).export()
        assertFalse(svg.contains("example.invalid"))
        assertFalse(svg.contains("Hidden tooltip"))
        assertEquals(0, xml(svg).getElementsByTagName("a").length)
    }

    @Test fun `cancellation inside the parser and during export escapes the fallback path`() {
        val source = "flowchart TD\nA --> B --> C"
        val cancelled = CancellationException()
        var calls = 0
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            merfolkScene(source, TestTextMeasurer()) {
                if (++calls == 2) throw cancelled
                false
            }
        })
        assertThrows(CancellationException::class.java) { merfolkDiagram(source, false) { true } }
        val interrupted = object : TextMeasurer by TestTextMeasurer() {
            override fun measure(batch: List<TextRequest>): List<TextMeasurement> = throw cancelled
        }
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            merfolkScene(source, interrupted) { false }
        })
        val scene = requireNotNull(parse(source))
        assertSame(cancelled, assertThrows(CancellationException::class.java) {
            MerfolkSvg(scene, scene.light, ensureActive = { throw cancelled }).export()
        })
    }

    private val ink = ColorRef.Literal(Rgba(25, 50, 75, 128))
    private val palette = Palette(listOf(PaletteEntry(Tokens.BACKGROUND, Rgba(255, 255, 255, 255))))

    private fun scene(op: DrawOp, width: Double = 200.5, height: Double = 100.25) = Scene(
        width, height, palette, palette, listOf(op), emptyList(), AdaptationReport(emptyList(), false),
    )

    private fun label(text: String) = DrawOp.Text(
        text, 14.0, 400, ink, Box(0.0, 0.0, 120.0, 21.0),
        listOf(TextLine(0, text.length, 2.5, 16.25, 115.125)),
        rotation = TextRotation(-90.0, 60.0, 10.5),
    )

    @Test fun `label text is inert XML and keeps measured placement even with fallback glyphs`() {
        val text = "</text><script>1</script><image href=\"x\"/> & café 水 🌲\u0000\uD800"
        val group = DrawOp.Group("\" onclick=\"alert(1)", listOf(label(text)))
        val drawing = scene(group)
        val svg = MerfolkSvg(drawing, palette).export()
        val root = xml(svg)
        assertEquals(0, root.getElementsByTagName("script").length)
        assertEquals(0, root.getElementsByTagName("image").length)
        assertFalse(svg.contains("onclick"))
        val element = root.getElementsByTagName("text").item(0) as Element
        assertEquals(text.dropLast(2) + "\ufffd\ufffd", element.textContent)
        assertEquals("2.5", element.getAttribute("x"))
        assertEquals("16.25", element.getAttribute("y"))
        assertEquals("115.125", element.getAttribute("textLength"))
        assertEquals("rotate(-90.0 60.0 10.5)", element.getAttribute("transform"))
        assertEquals("#19324b", element.getAttribute("fill"))
        assertEquals(128 / 255.0, element.getAttribute("fill-opacity").toDouble(), 0.0)

        val bytes = svg.encodeToByteArray().size
        assertTrue(bytes > svg.length)
        assertEquals(svg, MerfolkSvg(drawing, palette, byteLimit = bytes).export())
        assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(drawing, palette, byteLimit = bytes - 1).export() }
    }

    @Test fun `only generated internal gradient references are emitted and unknown colors stay inert`() {
        val bad = ColorRef.Token("url(https://example.invalid/paint)")
        val stroke = Stroke(ink, 3.0, listOf(4.0, 2.0), StrokeGradient(0.0, 1.0, 4.0, 5.0, ink, bad))
        val path = DrawOp.Path(listOf(PathCommand.MoveTo(0.0, 1.0),
            PathCommand.CubicTo(1.0, 2.0, 3.0, 4.0, 4.0, 5.0), PathCommand.Close), bad, stroke)
        val svg = MerfolkSvg(scene(path), palette).export()
        assertFalse(svg.contains("example.invalid"))
        val root = xml(svg)
        val shape = root.getElementsByTagName("path").item(0) as Element
        assertEquals("none", shape.getAttribute("fill"))
        assertEquals("url(#g1)", shape.getAttribute("stroke"))
        assertEquals("4.0 2.0", shape.getAttribute("stroke-dasharray"))
        assertEquals("M0.0 1.0C1.0 2.0 3.0 4.0 4.0 5.0Z", shape.getAttribute("d"))
        assertEquals("g1", (root.getElementsByTagName("linearGradient").item(0) as Element).getAttribute("id"))
    }

    @Test fun `reject invalid sides geometry and excessive scene work before recording`() {
        val text = label("Sample")
        for (bad in listOf(0.0, -1.0, 409_600.1, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(scene(text, width = bad), palette).export() }
            assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(scene(text, height = bad), palette).export() }
        }
        val invalid = DrawOp.Rect(0.0, Double.NaN, 1.0, 1.0, 0.0, ink, null)
        assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(scene(invalid), palette).export() }
        val tiny = Stroke(ink, 1.0, listOf(1e-50, 1e-50))
        val dashed = DrawOp.Rect(0.0, 0.0, 1.0, 1.0, 0.0, null, tiny)
        assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(scene(dashed), palette).export() }
        val huge = DrawOp.Path(java.util.Collections.nCopies(100_001, PathCommand.Close), ink, null)
        assertThrows(IllegalArgumentException::class.java) { MerfolkSvg(scene(huge), palette).export() }
    }
}
