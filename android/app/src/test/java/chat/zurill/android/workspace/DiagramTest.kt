package chat.zurill.android.workspace

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.zip.GZIPOutputStream
import org.junit.Assert.*
import org.junit.Test

class DiagramTest {
    @Test fun `bundled worker accepts the expanded limits and keeps remote resources disabled`() {
        val page = File("src/main/assets/diagram.html").readText()
        val options = page.substringAfter("pele.render(").substringBefore("});")
        assertEquals(600_000, Diagrams.MAX_SOURCE)
        for (option in listOf("limit: ${Diagrams.MAX_SOURCE}", "maxEdges: 8000", "outputLimit: 25600000",
            "links: false", "images: false", "responsive: false", "autoDirection: false")) {
            assertTrue(option, options.contains(option))
        }
        assertTrue(page.contains("default-src 'none'"))
        assertTrue(page.contains("img-src blob:"))
    }

    @Test fun `large PNG exports are sampled for display within both pixel and side budgets`() {
        assertEquals(900 to 450, diagramPreviewSize(900, 450))
        assertEquals(4096 to 1, diagramPreviewSize(8192, 1))
        val (width, height) = diagramPreviewSize(2000, 3000)
        assertTrue(width * height in 1_390_000..1_400_000)
        assertThrows(IllegalArgumentException::class.java) { diagramPreviewSize(2000, 3001) }
        assertThrows(IllegalArgumentException::class.java) { diagramPreviewSize(1, 8193) }
    }

    @Test fun `compressed vectors stream intact for repeated viewing and sharing with a bounded expanded size`() {
        fun result(bytes: ByteArray): String {
            val output = ByteArrayOutputStream()
            GZIPOutputStream(output).use { it.write(bytes) }
            return "AQID\n" + Base64.getEncoder().encodeToString(output.toByteArray())
        }
        val svg = ("<svg width=\"20000\">" + "<text>Órbita</text>".repeat(30_000) + "</svg>").encodeToByteArray()
        val files = DiagramFiles(result(svg))
        assertArrayEquals(byteArrayOf(1, 2, 3), files.png)
        repeat(2) { assertArrayEquals(svg, files.svgImage().use { it.readBytes() }) }
        assertThrows(IllegalArgumentException::class.java) { DiagramFiles(result("<html>".encodeToByteArray())) }
        val oversized = ByteArrayOutputStream()
        GZIPOutputStream(oversized).use { gzip ->
            gzip.write("<svg ".encodeToByteArray())
            val chunk = ByteArray(25_600)
            repeat(1000) { gzip.write(chunk) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            DiagramFiles("AQID\n" + Base64.getEncoder().encodeToString(oversized.toByteArray()))
        }
    }

    @Test fun `long diagram fallback keeps the complete source in bounded text layouts`() {
        val source = "a".repeat(1023) + "🚀\n" + "A --> B\n".repeat(75_000)
        val ranges = diagramSourceRanges(source)
        assertEquals(source, ranges.joinToString("") { source.substring(it) })
        assertTrue(ranges.all { it.last - it.first < 1024 && !source[it.first].isLowSurrogate() })
        assertTrue(ranges.all { source.substring(it).count { c -> c == '\n' } <= 32 })
    }
}
