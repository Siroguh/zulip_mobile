package chat.zurill.android.workspace

import chat.zurill.core.MatrixFence
import org.junit.Assert.*
import org.junit.Test

class MatrixLayoutTest {
    @Test fun `labels reserve one right column while cases share left margins`() {
        fun box(width: Float) = MathLayout(width, .8f, .2f) { _, _, _ -> }
        val rows = listOf(listOf(box(2f), box(4f)), listOf(box(1f), box(1f)))
        val base = matrixLayout(rows, MatrixFence.None, 1f, aligned = true)
        val numbered = matrixLayout(rows, MatrixFence.None, 1f, aligned = true, labels = listOf(box(2f), null))
        assertEquals(3f, numbered.width - base.width, .001f)
        assertEquals(base.height, numbered.height, .001f)
        val cases = MathColumns(rows, 1f, aligned = false, leftAligned = true)
        for (row in rows) {
            assertEquals(0f, cases.offset(0, row.first()), .001f)
            assertEquals(3f, cases.offset(1, row.last()), .001f)
        }
    }

    @Test fun `both sides meet at a common alignment point with one em between equation pairs`() {
        fun box(width: Int) = MathLayout(width.toFloat(), .8f, .2f) { _, _, _ -> }
        val rows = listOf(listOf(box(3), box(2), box(1), box(4)), listOf(box(1), box(3), box(2), box(1)))
        val aligned = MathColumns(rows, .75f, aligned = true)
        for (row in rows) {
            assertEquals(3f, aligned.offset(0, row[0]) + row[0].width, .001f)
            assertEquals(3f, aligned.offset(1, row[1]), .001f)
            assertEquals(8.75f, aligned.offset(2, row[2]) + row[2].width, .001f)
            assertEquals(8.75f, aligned.offset(3, row[3]), .001f)
        }
        assertEquals(12.75f, aligned.width, .001f)
        val matrix = MathColumns(rows, .75f, aligned = false)
        assertEquals(1f, matrix.offset(0, rows.last().first()), .001f)
        assertEquals(14.25f, matrix.width, .001f)
    }

    @Test fun `each column fits its widest term and each row fits both high and low terms`() {
        val tall = MathLayout(1f, 2f, .2f) { _, _, _ -> }
        val deep = MathLayout(2f, .5f, 1f) { _, _, _ -> }
        val cells = listOf(listOf(tall, deep), listOf(deep, tall))
        val bare = matrixLayout(cells, MatrixFence.None, 1f)
        assertTrue(bare.width > 5f)
        assertTrue(bare.height > 6f)
        for (fence in MatrixFence.entries) {
            val box = matrixLayout(cells, fence, 1f)
            assertEquals(bare.height, box.height, .001f)
            assertEquals(.26f, box.above - box.height / 2, .001f)
            if (fence != MatrixFence.None) assertTrue(box.width > bare.width)
        }
    }
}
