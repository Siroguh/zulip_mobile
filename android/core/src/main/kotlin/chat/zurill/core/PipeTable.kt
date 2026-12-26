package chat.zurill.core

private val divider = Regex(":?-{3,}:?")

internal fun tableAlignments(rules: List<String>): List<TableAlignment>? = rules.map { rule ->
    when {
        !divider.matches(rule) -> return null
        rule.startsWith(':') && rule.endsWith(':') -> TableAlignment.Center
        rule.startsWith(':') -> TableAlignment.Left
        rule.endsWith(':') -> TableAlignment.Right
        else -> TableAlignment.Default
    }
}

// Keep offsets into the original line: search hits refer to the untrimmed, escaped code.
private inline fun String.pipeCells(cell: (Int, Int) -> Unit) {
    var start = indexOfFirst { !it.isWhitespace() }
    if (start < 0) return
    val end = indexOfLast { !it.isWhitespace() } + 1
    if (this[start] == '|') start++
    var i = start
    while (i < end) {
        val char = this[i++]
        if (char == '|') {
            cell(start, i - 1)
            start = i
        } else if (char == '\\' && i < end && this[i] in "\\|") i++
    }
    if (start < end) cell(start, end)
}

// Decode only the two table escapes. If a hit begins or ends inside an escape,
// highlight its single displayed character without changing the displayed text.
private inline fun String.cellText(range: IntRange, hits: BooleanArray?, emit: (String, Boolean) -> Unit) {
    val part = StringBuilder()
    var marked = false
    var i = range.first
    while (i <= range.last) {
        var hit = hits?.get(i) == true
        if (this[i] == '\\' && i < range.last && this[i + 1] in "\\|") {
            i++
            hit = hit || hits?.get(i) == true
        }
        if (hit != marked && part.isNotEmpty()) {
            emit(part.toString(), marked)
            part.clear()
        }
        marked = hit
        part.append(this[i++])
    }
    if (part.isNotEmpty()) emit(part.toString(), marked)
}

internal fun tableCells(line: String): List<String> = buildList {
    line.pipeCells { start, end ->
        if (start == end) add("") else line.cellText(start until end, null) { text, _ -> add(text.trim()) }
    }
}

private val plainLanguages = setOf("", "text", "text only", "txt", "plain", "plain text", "plaintext")
private val label = Regex("""[\p{L}][\p{L}\p{M}\p{N} ()%-]{0,63}""")
private val value = Regex("""[\p{L}\p{M}\p{N}]+|[+-]?\d[\d.,]*[\p{Zs}\t]?[\p{Sc}%]?""")

/** Without a Markdown rule, require either a frame or padded columns with short labels
 * and simple data. Bare lowercase word pairs are indistinguishable from pipelines. */
private fun unruledTable(rows: List<List<String>>, framed: Boolean, padded: Boolean): Boolean {
    if (!rows.first().all(label::matches) || rows.any { row -> row.any(String::isEmpty) }) return false
    if (framed) return true
    val body = rows.drop(1)
    if (!padded || body.any { row -> !row.all(value::matches) }) return false
    val header = rows.first()
    return header.all { it.length > 1 && it.first().isUpperCase() && it.all(Char::isLetterOrDigit) } || header.indices.any { column ->
        val numbered = header[column].any(Char::isDigit)
        body.all { row -> if (numbered) row[column].any(Char::isDigit) else row[column].first().isDigit() }
    }
}

/** Optional presentation only. Never reinterpret code as HTML, inline Markdown or active links.
 * Reject the entire block on a mismatch; the table renderer eagerly measures every cell. */
fun Block.Code.pipeTable(): Block.Table? {
    if (text.length !in 1..16_384 || language.length > 16 || language.trim().lowercase() !in plainLanguages || '|' !in text) return null
    if (spans.size > 512 || spans.any { it.syntax != null || it.start < 0 || it.end !in it.start..text.length }) return null
    val rows = mutableListOf<List<String>>()
    val ranges = mutableListOf<List<IntRange>>()
    var alignment: List<TableAlignment>? = null
    var framed = true
    var padded = true
    var offset = 0
    for (line in text.trimEnd().splitToSequence('\n')) {
        val base = offset
        offset += line.length + 1
        if (rows.isEmpty() && line.isBlank()) continue
        if (rows.size >= 64 || '|' !in line) return null
        val trimmed = line.trim()
        framed = framed && trimmed.startsWith('|') && trimmed.endsWith('|')
        val cells = mutableListOf<IntRange>()
        line.pipeCells { start, end ->
            if (cells.size >= 12) return null
            if (cells.isNotEmpty()) padded = padded && line[start - 2].isWhitespace() && line[start].isWhitespace()
            var left = start
            var right = end
            while (left < right && line[left].isWhitespace()) left++
            while (left < right && line[right - 1].isWhitespace()) right--
            if (right - left > 256) return null
            cells.add(base + left until base + right)
        }
        if (cells.size < 2 || rows.isNotEmpty() && cells.size != rows.first().size) return null
        val values = cells.map { text.substring(it) }
        if (values.any { '-' in it } && values.all { value -> value.all { it == ':' || it == '-' } }) {
            if (rows.size != 1 || alignment != null) return null
            alignment = tableAlignments(values) ?: return null
            continue
        }
        if ((rows.size + 1) * cells.size > 256) return null
        ranges.add(cells)
        rows.add(values)
    }
    if (rows.size < 2 || rows.first().all(String::isEmpty)) return null
    if (alignment == null && !unruledTable(rows, framed, padded)) return null

    val hits = if (spans.isEmpty()) null else BooleanArray(text.length).apply {
        for (span in spans) if (span.match) fill(true, span.start, span.end)
    }
    val result = ranges.mapIndexed { index, row ->
        row.map { range -> Cell(index == 0, buildList {
            text.cellText(range, hits) { value, marked -> add(Run(value, highlight = marked)) }
        }) }
    }
    return Block.Table(result, alignment?.takeIf { it.any { a -> a != TableAlignment.Default } }.orEmpty())
}
