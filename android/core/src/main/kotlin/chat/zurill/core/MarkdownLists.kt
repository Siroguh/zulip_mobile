package chat.zurill.core

private val listPrefix = Regex("""^([ \t]*)([-+*]|([0-9]+)\.) """)

/** Only act on a single inserted newline. A paste, replacement or cursor move
 * must retain exactly the text produced by the editor. */
fun Selection.continueList(next: String, caret: Int): Selection? {
    if (start != end || caret != start + 1 || next.length != text.length + 1 || next[start] != '\n') return null
    val first = text.lastIndexOf('\n', start - 1) + 1
    val line = text.substring(first, start)
    val marker = listPrefix.find(line) ?: return null
    if (!next.regionMatches(0, text, 0, start) || !next.regionMatches(caret, text, start, text.length - start) || text.inCode(start)) return null
    if (marker.value.length == line.length) return Selection(text, first, start).insert("")
    val (indent, bullet, digits) = marker.destructured
    val following = if (digits.isEmpty()) bullet else {
        val number = digits.toLongOrNull()?.takeIf { it < Long.MAX_VALUE } ?: return null
        "${number + 1}."
    }
    return insert("\n$indent$following ")
}

/** Shift only selected list lines. Keep the same text selected, including
 * when the selection ends at the beginning of the next (unselected) line. */
fun Selection.indentList(increase: Boolean): Selection? {
    val code = CodeCursor(text)
    val changes = mutableListOf<Pair<Int, Int>>()
    var first = text.lastIndexOf('\n', start - 1) + 1
    do {
        val last = text.indexOf('\n', first).let { if (it == -1) text.length else it }
        val marker = listPrefix.find(text.substring(first, last))
        if (marker != null && !code.inside(first)) {
            val indent = marker.groupValues[1]
            val delta = when {
                increase -> 2
                indent.startsWith("  ") -> -2
                indent.isNotEmpty() -> -1
                else -> 0
            }
            changes += first to delta
        }
        first = last + 1
    } while (first < end)
    if (changes.isEmpty()) return null
    if (changes.all { it.second == 0 }) return this
    val result = buildString {
        var from = 0
        for ((at, delta) in changes) {
            append(text, from, at)
            if (delta > 0) append("  ")
            from = at - minOf(delta, 0)
        }
        append(text, from, text.length)
    }
    fun map(position: Int) = position + changes.sumOf { (at, delta) -> if (position < at) 0 else maxOf(delta, at - position) }
    return Selection(result, map(start), map(end))
}
