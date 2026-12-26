package chat.zurill.android.workspace

import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import chat.zurill.core.MathNode
import chat.zurill.core.MatrixFence
import kotlin.math.ceil

/** Local coordinates are relative to the baseline, in ems at the surrounding font size. */
internal class MathLayout(val width: Float, val above: Float, val below: Float,
                          val parts: List<MathLayout> = emptyList(),
                          val draw: VectorCanvas.(Paint, Float, Float) -> Unit) {
    val height get() = above + below

    fun paint(canvas: Canvas, color: Int, em: Float) {
        val saved = canvas.save()
        canvas.scale(em / 100, em / 100)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color }
        draw(VectorCanvas(canvas), paint, 0f, above * 100)
        canvas.restoreToCount(saved)
    }

    fun picture(color: Int, background: Int) = VectorPicture(ceil(width * 100).toInt() + 100,
        ceil(height * 100).toInt() + 100, background) {
        draw(this, Paint(Paint.ANTI_ALIAS_FLAG).also { it.color = color }, 50f, 50f + above * 100)
    }
}

private val roman = Typeface.SERIF
private val slanted = Typeface.create(roman, Typeface.ITALIC)
private val lineBreaks = setOf("=", "+", "−", "±", "≈", "≤", "≥")
private val tight = setOf("(", ")", "[", "]", "{", "}", "|", "!", ",", ".")
private val large = setOf("∫", "∑", "∏", "∮", "∬")

/** Summaries and inline text measure synchronously. Stop counting as soon as
 * the expression needs a separate row and background measurement. */
internal fun MathNode.quickToMeasure(): Boolean {
    var left = 128
    fun visit(node: MathNode?): Boolean {
        if (node == null) return true
        if (--left < 0) return false
        return when (node) {
            is MathNode.Glyph -> {
                left -= node.text.length - 1
                left >= 0
            }
            is MathNode.Space -> true
            is MathNode.Row -> node.items.all(::visit)
            is MathNode.Matrix -> node.rows.all { it.all(::visit) }
            is MathNode.Aligned -> node.rows.all { it.all(::visit) }
            is MathNode.Scripts -> visit(node.base) && visit(node.sup) && visit(node.sub)
            is MathNode.Radical -> visit(node.body) && visit(node.index)
            is MathNode.Fraction -> visit(node.top) && visit(node.bottom)
        }
    }
    return visit(this)
}

/** Only reflow the outer row. Fractions, limits, and parenthesized subexpressions
 * stay together. The original, continuous layout is used for both exports. */
internal fun MathNode.lines(layout: MathLayout, width: Float): List<MathLayout> {
    if (this !is MathNode.Row || width <= 0f || layout.width <= width) return listOf(layout)
    val boxes = layout.parts
    val result = mutableListOf<MathLayout>()
    var start = 0
    var next = 0
    var depth = 0
    var used = 0f
    var afterComma = false
    for ((i, node) in items.withIndex()) {
        val symbol = ((if (node is MathNode.Scripts) node.base else node) as? MathNode.Glyph)?.text
        if (depth == 0 && (afterComma || symbol in lineBreaks)) next = i
        afterComma = symbol == ","
        when (symbol) {
            "(", "[", "{" -> depth++
            ")", "]", "}" -> if (depth > 0) depth--
        }
        used += boxes[i].width
        if (used > width && next > start) {
            result += row(boxes.subList(start, next))
            start = next
            used = boxes.subList(start, i + 1).sumOf { it.width.toDouble() }.toFloat()
        }
    }
    result += row(boxes.subList(start, boxes.size))
    return result
}

private fun row(boxes: List<MathLayout>) = MathLayout(boxes.sumOf { it.width.toDouble() }.toFloat(),
    boxes.maxOfOrNull { it.above } ?: 0f, boxes.maxOfOrNull { it.below } ?: 0f, boxes) { paint, x, y ->
    var left = x
    for (box in boxes) {
        box.draw(this, paint, left, y)
        left += box.width * 100
    }
}

internal fun MathNode.layout(size: Float = 1f): MathLayout {
    val small = (size * .72f).coerceAtLeast(.52f)
    val rule = .052f * size
    val axis = -.26f * size
    return when (this) {
        is MathNode.Space -> MathLayout(size * em, 0f, 0f) { _, _, _ -> }
        is MathNode.Glyph -> {
            val font = if (italic) slanted else roman
            val gap = if (operator && text !in tight) .14f * size else .02f * size
            val scale = if (operator && text in large) 1.24f else 1f
            val px = 100 * size * scale
            val metric = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = px; typeface = font }
            val bounds = Rect().also { metric.getTextBounds(text, 0, text.length, it) }
            val left = gap + maxOf(0, -bounds.left) / 100f
            val width = left + maxOf(metric.measureText(text), bounds.right.toFloat()) / 100 + gap
            MathLayout(width, maxOf(.7f * size, -bounds.top / 100f) + .04f * size,
                maxOf(.12f * size, bounds.bottom / 100f) + .04f * size) { paint, x, y ->
                paint.textSize = px
                paint.typeface = font
                drawText(text, x + left * 100, y, paint)
            }
        }
        is MathNode.Row -> row(items.map { it.layout(size) })
        is MathNode.Matrix -> matrixLayout(rows.map { row -> row.map { it.layout(size) } }, fence, size)
        is MathNode.Aligned -> matrixLayout(rows.map { row -> row.map { it.layout(size) } }, MatrixFence.None, size,
            aligned = rows.first().size > 1, labels = labels.map { label ->
                if (label.isEmpty()) null else MathNode.Glyph(label, italic = false, operator = false).layout(size * .9f)
            })
        is MathNode.Fraction -> {
            val a = top.layout((size * .9f).coerceAtLeast(.52f))
            val b = bottom.layout((size * .9f).coerceAtLeast(.52f))
            val width = maxOf(a.width, b.width) + .32f * size
            val gap = .09f * size
            MathLayout(width, a.height + gap - axis, b.height + gap + axis) { paint, x, y ->
                val line = y + axis * 100
                paint.strokeWidth = rule * 100
                drawLine(x + 5 * size, line, x + width * 100 - 5 * size, line, paint)
                a.draw(this, paint, x + (width - a.width) * 50, line - (gap + a.below) * 100)
                b.draw(this, paint, x + (width - b.width) * 50, line + (gap + b.above) * 100)
            }
        }
        is MathNode.Radical -> {
            val root = index?.layout(small)
            val box = body.layout(size)
            val offset = maxOf(0f, (root?.width ?: 0f) - .28f * size)
            val width = offset + size * .82f + box.width
            val top = box.above + .08f * size
            MathLayout(width, maxOf(top + rule, (root?.height ?: 0f) + .36f * size), box.below) { paint, x, y ->
                val left = x + offset * 100
                val high = y - top * 100
                val low = y + box.below * 60
                root?.draw(this, paint, x, y - (.36f * size + root.below) * 100)
                paint.strokeWidth = rule * 100
                drawLine(left, y - 28 * size, left + 14 * size, y - 35 * size, paint)
                drawLine(left + 14 * size, y - 36 * size, left + 34 * size, low, paint)
                drawLine(left + 34 * size, low, left + 62 * size, high, paint)
                drawLine(left + 61 * size, high, x + width * 100, high, paint)
                box.draw(this, paint, left + 72 * size, y)
            }
        }
        is MathNode.Scripts -> {
            val box = base.layout(size)
            val up = sup?.layout(small)
            val down = sub?.layout(small)
            val extra = maxOf(up?.width ?: 0f, down?.width ?: 0f)
            val width = if (stacked) maxOf(box.width, extra) else box.width + extra
            val raise = if (stacked) box.above else maxOf(.36f * size, box.above - .52f * size)
            val lower = if (stacked) box.below else maxOf(if (up == null) -.22f * size else -.13f * size, box.below - .5f * size)
            MathLayout(width, maxOf(box.above, raise + (up?.height ?: 0f)), maxOf(box.below, lower + (down?.height ?: 0f))) { paint, x, y ->
                fun left(part: MathLayout) = x + if (stacked) (width - part.width) * 50 else box.width * 100
                box.draw(this, paint, if (stacked) left(box) else x, y)
                up?.draw(this, paint, left(up), y - (raise + up.below) * 100)
                down?.draw(this, paint, left(down), y + (lower + down.above) * 100)
            }
        }
    }
}
