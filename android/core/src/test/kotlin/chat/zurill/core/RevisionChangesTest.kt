package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class RevisionChangesTest {
    @Test fun `moves-only history suppresses edit metadata but keeps empty topics and same-topic channel moves`() {
        val versions = listOf(
            Revision(null, 101, "Intro", "Hello"),
            Revision(1, 102, "Intro", "private"),
            Revision(2, 103, "", "private"),
            Revision(3, 104, "", "private", 20, 30),
            Revision(1, 105, "", "secret"),
        )
        val moves = versions.visibleHistory(HistoryAccess.Moves)
        assertEquals(listOf(101L, 103L, 104L), moves.map { it.timestamp })
        assertTrue(moves.all { it.source == null })
        assertTrue(versions.visibleHistory(HistoryAccess.None).isEmpty())
        assertEquals("secret", versions.visibleHistory(HistoryAccess.All).last().source)
    }

    private fun changes(before: String, after: String, removed: List<String>, added: List<String>) {
        val result = revisionChanges(before, after)
        assertEquals(removed, result.removed.map { before.substring(it) })
        assertEquals(added, result.added.map { after.substring(it) })
        fun remaining(text: String, edits: List<IntRange>) = edits.asReversed().fold(text) { value, edit -> value.removeRange(edit) }
        assertEquals(remaining(before, result.removed), remaining(after, result.added))
    }

    @Test fun `retain unchanged words between edits and compare Markdown including link targets`() {
        changes("See [more](/one) on Friday", "See [more](/two) on Sunday", listOf("one", "Friday"), listOf("two", "Sunday"))
        changes("hello", "**hello**", emptyList(), listOf("**", "**"))
        changes("same", "same", emptyList(), emptyList())
        changes("hello\n", "hello", listOf("\n"), emptyList())
        changes("", "hi", emptyList(), listOf("hi"))
    }

    @Test fun `supplementary characters remain whole and long rewrites keep unchanged edges`() {
        changes("a 😀 test", "a 😄 test", listOf("😀"), listOf("😄"))
        val old = "a ".repeat(4_000) + "old"
        val new = "b ".repeat(4_000) + "new"
        changes("intro $old end", "intro $new end", listOf(old), listOf(new))
    }
}
