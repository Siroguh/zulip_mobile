package chat.zurill.android.workspace

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

class DiagramPngTest {
    private fun size(width: String, height: String): Pair<Int, Int> {
        val svg = """<svg xmlns="http://www.w3.org/2000/svg" class="pele pele-flowchart" viewBox="0 0 $width $height" width="$width" height="$height" style=""><rect width="100%" height="100%"/></svg>"""
        return diagramPngSize(svg.byteInputStream())
    }

    @Test fun `export triples original dimensions before rounding and preserves both raster limits`() {
        assertEquals(516 to 228, size("172", "76"))
        assertEquals(571 to 302, size("190.5", "100.9"))
        assertEquals(8192 to 1, size("409600", "1"))
        assertEquals(546 to 8192, size("600", "9000"))
        assertEquals(2000 to 3000, size("2000", "3000"))
        // Original dimensions of the orbital rescue fixture with the bundled renderer.
        assertEquals(1291 to 4646, size("2163", "7782"))
    }

    @Test fun `size comes only from the bounded root prefix`() {
        for (invalid in listOf("0", "-1", "409601", "NaN", "100%", "1px")) {
            assertThrows(IllegalArgumentException::class.java) { size(invalid, "5") }
            assertThrows(IllegalArgumentException::class.java) { size("5", invalid) }
        }
        val svg = ("<svg><rect width=\"100\" height=\"100\"/>" + "x".repeat(1024)).byteInputStream()
        val before = svg.available()
        assertThrows(IllegalArgumentException::class.java) { diagramPngSize(svg) }
        assertEquals(256, before - svg.available())
    }

    @Test fun `only the fixed document and its inert image are routable`() {
        val origin = "https://diagram-png.zurill.invalid/"
        val image = "${origin}diagram.svg"
        assertTrue(diagramPngRequestAllowed(true, "GET", origin))
        assertTrue(diagramPngRequestAllowed(false, "GET", image))
        assertFalse(diagramPngRequestAllowed(true, "GET", image))
        assertFalse(diagramPngRequestAllowed(false, "GET", origin))
        assertFalse(diagramPngRequestAllowed(false, "POST", image))
        for (url in listOf("$image?other", "file:///diagram.svg", "content://diagram.svg", "https://other.invalid/diagram.svg")) {
            assertFalse(diagramPngRequestAllowed(false, "GET", url))
        }
        val page = File("src/main/assets/diagram-png.html").readText()
        val script = page.substringAfter("<script>").substringBefore("</script>")
        val hash = MessageDigest.getInstance("SHA-256").digest(script.encodeToByteArray())
        assertTrue(page.contains("default-src 'none'; script-src 'sha256-${Base64.getEncoder().encodeToString(hash)}'; img-src $image;"))
        assertTrue(page.contains("<img src=\"diagram.svg\""))
        assertFalse(script.contains("innerHTML"))
        assertFalse(script.contains("pele", ignoreCase = true))
    }

    @Test fun `only a bounded PNG matching the requested dimensions can be shared`() {
        val reply = "iVBORw0KGgoAAAANSUhEUgAAAAMAAAAGCAIAAACJh7NbAAAADElEQVR4nGNgIB8AAAA8AAHv0u5SAAAAAElFTkSuQmCC"
        assertArrayEquals(Base64.getDecoder().decode(reply), decodeDiagramPng(reply, 3, 6))
        assertThrows(IllegalArgumentException::class.java) { decodeDiagramPng(reply, 6, 3) }
        for (bad in listOf("", "0", "bad data", "A" + reply.drop(1), reply.dropLast(4), reply.padEnd(8_000_004, 'A'))) {
            assertThrows(IllegalArgumentException::class.java) { decodeDiagramPng(bad, 3, 6) }
        }
    }
}
