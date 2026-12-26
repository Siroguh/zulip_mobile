package chat.zurill.android.workspace

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntSize
import java.io.IOException
import java.io.OutputStream
import org.junit.Assert.*
import org.junit.Test

class MerfolkPresentationTest {
    @Test fun `fit uses fractional scene bounds and zoom preserves the point under the fingers`() {
        val view = DiagramViewport(200.5f, 100.25f, IntSize(802, 802))
        assertEquals(4f, view.scale, 0f)
        assertEquals(0f, view.left, 0f)
        assertEquals(200.5f, view.top, 0f)
        val focus = Offset(601.5f, 451.125f)
        val x = (focus.x - view.left) / view.scale
        val y = (focus.y - view.top) / view.scale
        view.transform(4f, focus)
        assertEquals(16f, view.scale, 0f)
        assertEquals(focus.x, view.left + x * view.scale, 0f)
        assertEquals(focus.y, view.top + y * view.scale, 0f)

        view.transform(1f, pan = Offset(10_000f, -10_000f))
        assertEquals(0f, view.left, 0f)
        assertEquals(-802f, view.top, 0f)
        view.transform(0f)
        assertEquals(1f, view.zoom, 0f)
        assertEquals(200.5f, view.top, 0f)
    }

    @Test fun `tall diagrams stay centered on the short axis and zoom stays bounded`() {
        val view = DiagramViewport(100f, 400f, IntSize(600, 800))
        view.transform(2f, pan = Offset(60f, 100f))
        assertEquals(100f, view.left, 0f)
        assertEquals(-300f, view.top, 0f)
        view.transform(Float.NaN)
        view.transform(2f, pan = Offset(Float.POSITIVE_INFINITY, 0f))
        assertEquals(2f, view.zoom, 0f)
        view.transform(1024f)
        assertEquals(512f, view.zoom, 0f)
        view.transform(0f)
        assertEquals(200f, view.left, 0f)
        assertEquals(0f, view.top, 0f)
    }

    @Test fun `native export uses full natural dimensions within side and pixel budgets`() {
        assertEquals(571 to 302, diagramPngSize(190.5, 100.9))
        assertEquals(1 to 8192, diagramPngSize(1.0, 409_600.0))
        assertEquals(3000 to 2000, diagramPngSize(6000.0, 4000.0))
        for (invalid in listOf(0.0, -1.0, 409_601.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { diagramPngSize(invalid, 10.0) }
            assertThrows(IllegalArgumentException::class.java) { diagramPngSize(10.0, invalid) }
        }
    }

    @Test fun `compression streams up to six MB and rejects every write after overflow`() {
        var written = 0
        val png = DiagramPngOutput(object : OutputStream() {
            override fun write(value: Int) { written++ }
            override fun write(bytes: ByteArray, offset: Int, length: Int) { written += length }
        })
        val chunk = ByteArray(60_000)
        repeat(99) { png.write(chunk) }
        png.write(chunk, 1, chunk.size - 1)
        png.write(0)
        assertFalse(png.failed)
        assertEquals(6_000_000, written)
        png.write(chunk)
        png.write(0)
        assertTrue(png.failed)
        assertEquals(6_000_000, written)
    }

    @Test fun `encoder callback failure prevents sharing a partial PNG`() {
        val png = DiagramPngOutput(object : OutputStream() {
            override fun write(value: Int) { throw IOException() }
        })
        png.write(0)
        assertTrue(png.failed)
    }
}
