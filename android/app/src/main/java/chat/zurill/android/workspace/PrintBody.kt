package chat.zurill.android.workspace

import android.graphics.*
import android.text.*
import android.text.style.*
import androidx.core.graphics.withTranslation
import chat.zurill.core.*
import java.time.ZoneId
import kotlin.math.ceil

/** Keep selectable text in StaticLayout. Each picture, formula and short table row
 * occupies one indivisible line box, so pagination can use the same line metrics. */
private class PrintBox(private val width: Int, private val above: Int, private val below: Int = 0,
                       private val drawBox: Canvas.() -> Unit) : ReplacementSpan() {
    override fun getSize(paint: Paint, text: CharSequence, start: Int, end: Int, fm: Paint.FontMetricsInt?): Int {
        fm?.apply {
            ascent = -above
            top = ascent
            descent = below
            bottom = descent
        }
        return width
    }

    override fun draw(canvas: Canvas, text: CharSequence, start: Int, end: Int, x: Float, top: Int, y: Int, bottom: Int,
                      paint: Paint) = canvas.withTranslation(x, (y - above).toFloat()) { drawBox() }
}

private fun SpannableStringBuilder.style(span: Any, start: Int, end: Int = length) {
    if (end > start) setSpan(span, start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

private fun SpannableStringBuilder.box(box: PrintBox) {
    append("\uFFFC", box, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
}

internal class PrintBody(private val width: Int, height: Int, private val clock: ClockFormat) {
    private val maxHeight = minOf(240, height / 2)
    private val zone = ZoneId.systemDefault()

    fun appendTo(text: SpannableStringBuilder, message: PrintMessage, pictures: List<Bitmap?>) {
        if (message.blocks.isEmpty()) text.append(message.text) else text.blocks(message.blocks, width)
        for (index in message.images) {
            val bitmap = pictures.getOrNull(index) ?: continue
            val scale = minOf(.65f, width.toFloat() / bitmap.width, maxHeight.toFloat() / bitmap.height)
            val bounds = RectF(0f, 4f, bitmap.width * scale, 4f + bitmap.height * scale)
            text.append('\n')
            text.box(PrintBox(ceil(bounds.width()).toInt(), ceil(bounds.bottom).toInt(), 3) {
                drawBitmap(bitmap, null, bounds, Paint(Paint.FILTER_BITMAP_FLAG))
            })
        }
    }

    private fun SpannableStringBuilder.blocks(items: List<Block>, space: Int) {
        for ((i, block) in items.withIndex()) {
            if (i > 0) append('\n')
            val start = length
            when (block) {
                is Block.Paragraph -> {
                    runs(block.spans, space)
                    if (block.heading > 0) {
                        style(StyleSpan(Typeface.BOLD), start)
                        style(AbsoluteSizeSpan(when (block.heading) { 1 -> 16; 2 -> 14; else -> 12 }), start)
                    }
                }
                is Block.Item -> {
                    append(block.marker).append(' ')
                    blocks(block.body, space - 16)
                }
                is Block.Quote -> {
                    blocks(block.body, space - 8)
                    if (space >= 64) style(QuoteSpan(Color.GRAY, 2, 6), start)
                }
                is Block.Table -> table(block, space)
                is Block.Code -> {
                    append(block.text)
                    style(TypefaceSpan("monospace"), start)
                    style(AbsoluteSizeSpan(10), start)
                    style(BackgroundColorSpan(Color.rgb(244, 244, 244)), start)
                    for (token in block.spans) {
                        val color = when (token.syntax) {
                            Syntax.Keyword, Syntax.Type -> Color.rgb(92, 40, 130)
                            Syntax.Literal, Syntax.Added -> Color.rgb(22, 98, 56)
                            Syntax.Comment -> Color.DKGRAY
                            Syntax.Number, Syntax.Function -> Color.rgb(26, 74, 141)
                            Syntax.Removed -> Color.rgb(145, 27, 38)
                            null -> Color.BLACK
                        }
                        style(ForegroundColorSpan(color), start + token.start, start + token.end)
                        if (token.match) style(BackgroundColorSpan(mark), start + token.start, start + token.end)
                    }
                }
                Block.Rule -> append("────────")
                is Block.Spoiler, is Block.LinkPreview, is Block.ImagePreview -> Unit
            }
        }
    }

    private fun SpannableStringBuilder.runs(items: List<Run>, space: Int) {
        for (run in items) {
            val start = length
            val math = run.math?.layout?.layout()
            if (math != null && math.width > 0 && math.height > 0) {
                val size = minOf(12f, space / math.width, (maxHeight - 4) / math.height)
                if (size >= 8f) {
                    box(PrintBox(ceil(math.width * size).toInt(), ceil(math.above * size).toInt() + 2,
                        ceil(math.below * size).toInt() + 2) { withTranslation(0f, 2f) { math.paint(this, Color.BLACK, size) } })
                    continue
                }
            }
            append(run.time?.atZone(zone)?.let(clock::global) ?: run.unicode?.label ?: run.text)
            if (run.code) {
                style(TypefaceSpan("monospace"), start)
                style(BackgroundColorSpan(Color.rgb(240, 240, 240)), start)
            }
            if (run.bold) style(StyleSpan(Typeface.BOLD), start)
            if (run.italic) style(StyleSpan(Typeface.ITALIC), start)
            if (run.strike) style(StrikethroughSpan(), start)
            if (run.highlight) style(BackgroundColorSpan(mark), start)
        }
    }

    private fun SpannableStringBuilder.table(table: Block.Table, space: Int) {
        val columns = table.rows.maxOfOrNull { it.size } ?: return
        val cellWidth = space / columns.coerceAtLeast(1)
        for ((i, row) in table.rows.withIndex()) {
            if (i > 0) append('\n')
            val cells = if (cellWidth < 48) emptyList() else row.mapIndexed { column, cell ->
                val value = SpannableStringBuilder().apply { runs(cell.spans, cellWidth - 8) }
                    .withTableAlignment(table.alignments.getOrNull(column))
                val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10f; isFakeBoldText = cell.header }
                StaticLayout.Builder.obtain(value, 0, value.length, paint, cellWidth - 8).build()
            }
            val height = (cells.maxOfOrNull { it.height } ?: 0) + 6
            if (cells.isEmpty() || height > maxHeight) {
                // Very wide or tall rows need normal wrapping and page breaks.
                for ((j, cell) in row.withIndex()) {
                    if (j > 0) append(" | ")
                    val start = length
                    runs(cell.spans, space)
                    if (cell.header) style(StyleSpan(Typeface.BOLD), start)
                }
            } else box(PrintBox(cells.size * cellWidth, height) {
                val border = Paint().apply { color = Color.LTGRAY; strokeWidth = .5f; style = Paint.Style.STROKE }
                for ((j, cell) in cells.withIndex()) {
                    val x = (j * cellWidth).toFloat()
                    drawRect(x, 0f, x + cellWidth, height.toFloat(), border)
                    withTranslation(x + 4f, 3f) { cell.draw(this) }
                }
            })
        }
    }

    private companion object { val mark = Color.rgb(255, 235, 159) }
}
