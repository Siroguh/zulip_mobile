package chat.zurill.core

/** Use the visible cell labels, never link targets or HTML. Preserve empty cells and embedded newlines. */
data class TableExport(val rows: List<List<String>>, val headers: Set<Pair<Int, Int>>, val alignments: List<TableAlignment> = emptyList()) {
    val columns = rows.maxOfOrNull { it.size } ?: 0

    fun writeCsv(output: Appendable) = with(output) {
        for (row in rows) {
            repeat(columns) { index ->
                if (index > 0) append(',')
                val value = row.getOrNull(index).orEmpty()
                append('"')
                // Quoting alone doesn't stop spreadsheets from evaluating formula-like cells.
                val start = value.firstOrNull { !it.isWhitespace() && it != '\uFEFF' }
                if (start != null && start in "=+-@＝＋－＠" && !number.matches(value)) append('\'')
                append(value.replace("\"", "\"\""))
                append('"')
            }
            append("\r\n")
        }
    }

    private companion object {
        val number = Regex("""[+-][0-9]+(?:\.[0-9]+)?""")
    }
}

fun Block.Table.export(label: (Run) -> String): TableExport {
    val headers = mutableSetOf<Pair<Int, Int>>()
    val text = rows.mapIndexed { y, row ->
        row.mapIndexed { x, cell ->
            if (cell.header) headers.add(y to x)
            cell.spans.joinToString("", transform = label)
        }
    }
    return TableExport(text, headers, alignments)
}
