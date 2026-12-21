package chat.rill.android.workspace

import android.graphics.Path
import chat.rill.core.MatrixFence

/** Each row shares a baseline, so a tall fraction can't overlap the adjacent row.
 * Center the complete matrix on the surrounding equation's mathematical axis. */
internal fun matrixLayout(rows: List<List<MathLayout>>, fence: MatrixFence, size: Float): MathLayout {
    val widths = rows.first().indices.map { column -> rows.maxOf { it[column].width } }
    val above = rows.map { row -> maxOf(size * .76f, row.maxOf { it.above }) }
    val below = rows.map { row -> maxOf(size * .18f, row.maxOf { it.below }) }
    val gap = size * .32f
    val side = if (fence == MatrixFence.None) .12f * size else .56f * size
    val width = widths.sum() + widths.lastIndex * size + 2 * side
    val height = above.sum() + below.sum() + gap * rows.size
    val ascent = height / 2 + size * .26f
    return MathLayout(width, ascent, height - ascent) { paint, x, y ->
        val top = y - ascent * 100
        var baseline = top + gap * 50
        for ((i, row) in rows.withIndex()) {
            baseline += above[i] * 100
            var left = x + side * 100
            for ((j, box) in row.withIndex()) {
                box.draw(this, paint, left + (widths[j] - box.width) * 50, baseline)
                left += (widths[j] + size) * 100
            }
            baseline += (below[i] + gap) * 100
        }
        if (fence != MatrixFence.None) {
            paint.strokeWidth = size * 5
            val path = Path()
            path.delimiter(fence, x, top, size, height * 100)
            path.delimiter(fence, x + width * 100, top, -size, height * 100)
            stroke(path, paint)
        }
    }
}

/** A negative horizontal scale mirrors the left delimiter for the right side. */
private fun Path.delimiter(fence: MatrixFence, x: Float, y: Float, scale: Float, height: Float) {
    fun at(offset: Int) = x + scale * offset
    val inset = kotlin.math.abs(scale) * 3
    val top = y + inset
    val middle = y + height / 2
    val bottom = y + height - inset
    val bend = minOf(height / 5, inset * 12)
    when (fence) {
        MatrixFence.None -> Unit
        MatrixFence.Single -> { moveTo(at(23), top); lineTo(at(23), bottom) }
        MatrixFence.Double -> for (offset in listOf(14, 30)) { moveTo(at(offset), top); lineTo(at(offset), bottom) }
        MatrixFence.Square -> {
            moveTo(at(40), top); lineTo(at(14), top); lineTo(at(14), bottom); lineTo(at(40), bottom)
        }
        MatrixFence.Round -> {
            moveTo(at(42), top)
            cubicTo(at(2), top + bend, at(2), bottom - bend, at(42), bottom)
        }
        MatrixFence.Curly -> {
            moveTo(at(46), top)
            quadTo(at(24), top, at(24), top + bend)
            lineTo(at(24), middle - bend)
            quadTo(at(24), middle, at(5), middle)
            quadTo(at(24), middle, at(24), middle + bend)
            lineTo(at(24), bottom - bend)
            quadTo(at(24), bottom, at(46), bottom)
        }
    }
}
