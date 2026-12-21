package chat.rill.android.workspace

import chat.rill.core.MatrixFence
import org.junit.Assert.*
import org.junit.Test

class MatrixLayoutTest {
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
