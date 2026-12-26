package chat.zurill.android.workspace

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.text.TextUtils
import androidx.compose.ui.graphics.asComposePath
import androidx.compose.ui.graphics.toSvg
import chat.zurill.android.R
import java.io.Writer
import kotlin.math.ceil
import kotlin.math.sqrt

/** Use the same coordinates for the on-device drawing and both export formats. */
internal class VectorPicture(val width: Int, val height: Int, private val background: Int,
                             private val draw: VectorCanvas.() -> Unit) {
    init { require(width in 1..65536 && height in 1..65536) }

    fun bitmap(maxSide: Int, pixels: Int): Bitmap {
        val scale = minOf(3f, maxSide.toFloat() / maxOf(width, height), sqrt(pixels.toFloat() / width / height))
        val image = Bitmap.createBitmap(ceil(width * scale).toInt(), ceil(height * scale).toInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        canvas.drawColor(background)
        canvas.scale(scale, scale)
        VectorCanvas(canvas).draw()
        return image
    }

    fun exports(name: String) = listOf(
        Export(R.string.share_svg, "$name.svg") { stream ->
            val out = stream.bufferedWriter()
            out.write("""<svg xmlns="http://www.w3.org/2000/svg" width="$width" height="$height" viewBox="0 0 $width $height">""")
            out.write("""<rect width="100%" height="100%" fill="${background.rgb()}"/>""")
            VectorCanvas(null, out).draw()
            out.write("</svg>")
            out.flush()
        },
        Export(R.string.share_png, "$name.png") { stream ->
            val image = bitmap(4096, 4_000_000)
            try { check(image.compress(Bitmap.CompressFormat.PNG, 100, stream)) } finally { image.recycle() }
        },
    )
}

private fun Int.rgb() = "#" + (this and 0xffffff).toString(16).padStart(6, '0')

internal class VectorCanvas(private val canvas: Canvas?, private val svg: Writer? = null) {
    fun rect(x: Int, y: Int, width: Int, height: Int, color: Int, radius: Int = 0) {
        if (width <= 0 || height <= 0) return
        canvas?.drawRoundRect(x.toFloat(), y.toFloat(), (x + width).toFloat(), (y + height).toFloat(),
            radius.toFloat(), radius.toFloat(), Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color })
        svg?.write("""<rect x="$x" y="$y" width="$width" height="$height" rx="$radius" fill="${color.rgb()}"/>""")
    }

    fun label(text: String, x: Int, baseline: Int, paint: Paint) {
        if (text.isBlank()) return
        canvas?.drawText(text, x.toFloat(), baseline.toFloat(), paint)
        if (svg == null) return
        val escaped = TextUtils.htmlEncode(text.filterNot { it.isISOControl() || it == '\uFFFE' || it == '\uFFFF' })
        val length = paint.measureText(text)
        svg.write("""<text x="$x" y="$baseline" fill="${paint.color.rgb()}" font-family="Inter, sans-serif" font-size="${paint.textSize}" font-weight="${paint.typeface.weight}" textLength="$length" lengthAdjust="spacingAndGlyphs" xml:space="preserve">$escaped</text>""")
    }

    fun drawLine(x1: Float, y1: Float, x2: Float, y2: Float, paint: Paint) {
        canvas?.drawLine(x1, y1, x2, y2, paint)
        svg?.write("""<path d="M$x1 $y1 L$x2 $y2" stroke="${paint.color.rgb()}" stroke-width="${paint.strokeWidth}"/>""")
    }

    fun stroke(path: Path, paint: Paint) {
        canvas?.drawPath(path, Paint(paint).apply { style = Paint.Style.STROKE })
        svg?.write("""<path d="${path.asComposePath().toSvg(false)}" fill="none" stroke="${paint.color.rgb()}" stroke-width="${paint.strokeWidth}"/>""")
    }

    // Equations use glyph outlines so the recipient doesn't need the same math fonts.
    fun drawText(text: String, x: Float, y: Float, paint: Paint) {
        canvas?.drawText(text, x, y, paint)
        if (svg == null || text.isBlank()) return
        val path = Path()
        paint.getTextPath(text, 0, text.length, x, y, path)
        check(!path.isEmpty)
        svg.write("""<path fill="${paint.color.rgb()}" d="${path.asComposePath().toSvg(false)}"/>""")
    }
}
