package chat.zurill.android.workspace

import org.junit.Assert.*
import org.junit.Test

class TextPagesTest {
    @Test fun `short messages stay whole and long messages start with author and first line`() {
        val pages = TextPages<String>(100)
        pages.add("one", 3, 3) { it * 20 }
        pages.add("two", 3, 3) { it * 20 }
        pages.add("long", 21, 3) { it * 10 }
        pages.add("last", 3, 3) { it * 10 }
        assertEquals(listOf(listOf("one"), listOf("two"), listOf("long"), listOf("long"), listOf("long", "last")),
            pages.items.map { page -> page.map { it.block } })
        val long = pages.items.flatten().filter { it.block == "long" }
        assertEquals(listOf(0, 100, 200), long.map { it.top })
        assertEquals(listOf(100, 100, 10), long.map { it.height })
        assertEquals(22, pages.items.last().last().y)
    }

    @Test fun `split at measured baselines and reject impossible paper and excessive pages`() {
        val pages = TextPages<Int>(60)
        pages.add(1, 5, 3, listOf(0, 15, 27, 55, 74, 91)::get)
        assertEquals(listOf(55, 36), pages.items.flatten().map { it.height })
        assertThrows(IllegalArgumentException::class.java) { pages.add(2, 1, 1) { it * 61 } }
        assertThrows(IllegalArgumentException::class.java) { TextPages<Int>(60).add(3, 201, 1) { it * 60 } }
    }
}
