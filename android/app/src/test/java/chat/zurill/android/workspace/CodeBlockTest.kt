package chat.zurill.android.workspace

import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.text.font.FontWeight
import chat.zurill.core.Block
import chat.zurill.core.CodeSpan
import chat.zurill.core.Syntax
import org.junit.Assert.*
import org.junit.Test

class CodeBlockTest {
    @Test fun `visible code pages clip styles to local offsets and preserve nested hits`() {
        val source = "if ".repeat(4000) + "comment"
        val spans = List(4000) { CodeSpan(it * 3, it * 3 + 2, Syntax.Keyword) } +
            CodeSpan(12_000, source.length, Syntax.Comment, match = true)
        val block = Block.Code("example", source, spans)
        val page = block.styled(lightColorScheme(), "", 11_998, 12_004)
        assertEquals("f comm", page.text)
        assertEquals(listOf(0 to 1, 2 to 6), page.spanStyles.map { it.start to it.end })
        assertEquals(FontWeight.Bold, page.spanStyles.last().item.fontWeight)
        assertEquals(source, block.text)
    }
}
