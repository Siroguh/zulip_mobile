package chat.rill.core

import java.text.BreakIterator
import java.util.Locale

/** Preserve the original and actual moves when an organization restricts
 * history. Even timestamps and authors of content-only edits stay private. */
internal fun List<Revision>.visibleHistory(access: HistoryAccess): List<Revision> = when (access) {
    HistoryAccess.None -> emptyList()
    HistoryAccess.All -> this
    HistoryAccess.Moves -> filterIndexed { index, revision ->
        index == 0 || revision.previousChannel != null || revision.channel != null || revision.topic != get(index - 1).topic
    }.map { it.copy(source = null) }
}

/** UTF-16 ranges into the two original Markdown snapshots. Never derive source
 * from rendered HTML: even a change to a link destination matters. */
data class RevisionChanges(val removed: List<IntRange>, val added: List<IntRange>)

private fun String.tokens(): List<String> = buildList {
    val words = BreakIterator.getWordInstance(Locale.ROOT)
    words.setText(this@tokens)
    var start = words.first()
    var end = words.next()
    while (end != BreakIterator.DONE) {
        add(substring(start, end))
        start = end
        end = words.next()
    }
}

/** Trim unchanged edges before matching words. For large rewrites, show the
 * entire changed passage rather than allocating a quadratic table. */
fun revisionChanges(before: String, after: String): RevisionChanges {
    if (before == after) return RevisionChanges(emptyList(), emptyList())
    val left = before.tokens()
    val right = after.tokens()
    val common = minOf(left.size, right.size)
    var start = 0
    while (start < common && left[start] == right[start]) start++
    var tail = 0
    while (tail < common - start && left[left.lastIndex - tail] == right[right.lastIndex - tail]) tail++
    val rows = left.size - tail - start
    val cols = right.size - tail - start
    val matches = if (rows > 0 && cols > 0 && (rows + 1L) * (cols + 1L) <= 100_000) {
        val lengths = IntArray((rows + 1) * (cols + 1))
        for (i in rows - 1 downTo 0) for (j in cols - 1 downTo 0) {
            val at = i * (cols + 1) + j
            lengths[at] = if (left[start + i] == right[start + j]) 1 + lengths[at + cols + 2]
                else maxOf(lengths[at + 1], lengths[at + cols + 1])
        }
        lengths
    } else null
    val removed = mutableListOf<IntRange>()
    val added = mutableListOf<IntRange>()
    var i = 0
    var j = 0
    var a = left.take(start).sumOf { it.length }
    var b = a
    var from = a
    var to = b
    fun flush() {
        if (from < a) removed += from until a
        if (to < b) added += to until b
    }
    while (i < rows || j < cols) {
        val at = i * (cols + 1) + j
        when {
            matches != null && i < rows && j < cols && left[start + i] == right[start + j] -> {
                flush()
                a += left[start + i++].length
                b += right[start + j++].length
                from = a
                to = b
            }
            j == cols || i < rows && (matches == null || matches[at + cols + 1] >= matches[at + 1]) -> a += left[start + i++].length
            else -> b += right[start + j++].length
        }
    }
    flush()
    return RevisionChanges(removed, added)
}
