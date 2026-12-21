package chat.rill.core

/** Local producer for the same MathML subset the native client displays.
 * Leave unfamiliar TeX intact so a preview never silently changes the expression. */
internal fun localMath(source: String, display: Boolean): String {
    val mode = if (display) " display=\"block\"" else ""
    val body = if (source.length <= 512) LocalFormula(source).row(0) else null
    val math = "<span class=\"katex\"><span class=\"katex-mathml\"><math xmlns=\"http://www.w3.org/1998/Math/MathML\"$mode>" +
        "<semantics>${body.orEmpty()}<annotation encoding=\"application/x-tex\">${source.escaped()}</annotation></semantics></math></span></span>"
    return if (display) "<span class=\"katex-display\">$math</span>" else math
}

private val mathOperators = mapOf("cdot" to "⋅", "times" to "×", "sum" to "∑", "prod" to "∏", "int" to "∫",
    "oint" to "∮", "cdots" to "⋯", "ldots" to "…", "in" to "∈", "notin" to "∉", "le" to "≤", "ge" to "≥",
    "leq" to "≤", "geq" to "≥", "neq" to "≠", "pm" to "±", "to" to "→", "approx" to "≈")
private val mathSymbols = mapOf("infty" to "∞", "forall" to "∀", "exists" to "∃", "partial" to "∂", "nabla" to "∇")

private class LocalFormula(private val source: String) {
    private var cursor = 0
    private fun take(c: Char): Boolean {
        if (source.getOrNull(cursor) != c) return false
        cursor++
        return true
    }

    fun row(depth: Int, cell: Boolean = false): String? {
        if (depth > 12) return null
        val items = StringBuilder()
        while (cursor < source.length && source[cursor] != '}') {
            if (source[cursor].isWhitespace()) { cursor++; continue }
            if (cell && (source[cursor] == '&' || source.startsWith("\\\\", cursor) || source.startsWith("\\end{", cursor))) break
            val base = atom(depth) ?: return null
            var sub: String? = null
            var sup: String? = null
            while (true) {
                when {
                    sub == null && take('_') -> sub = atom(depth) ?: return null
                    sup == null && take('^') -> sup = atom(depth) ?: return null
                    else -> break
                }
            }
            items.append(when {
                sub != null && sup != null -> "<msubsup>$base$sub$sup</msubsup>"
                sub != null -> "<msub>$base$sub</msub>"
                sup != null -> "<msup>$base$sup</msup>"
                else -> base
            })
        }
        if (cell) {
            if (items.isEmpty()) return null
        } else if (depth == 0 && cursor < source.length || depth > 0 && !take('}')) return null
        return "<mrow>$items</mrow>"
    }

    private fun matrix(depth: Int): String? {
        val fence = MatrixFence.entries.find { source.startsWith("{${it.environment}}", cursor) } ?: return null
        cursor += fence.environment.length + 2
        val end = "\\end{${fence.environment}}"
        val table = StringBuilder("<mtable><mtr>")
        while (true) {
            table.append("<mtd>").append(row(depth + 1, cell = true) ?: return null).append("</mtd>")
            when {
                take('&') -> continue
                source.startsWith("\\\\", cursor) -> {
                    cursor += 2
                    // A row-spacing option is not a cell containing a bracketed value.
                    if (source.substring(cursor).trimStart().startsWith('[')) return null
                    table.append("</mtr><mtr>")
                }
                source.startsWith(end, cursor) -> { cursor += end.length; break }
                else -> return null
            }
        }
        table.append("</mtr></mtable>")
        if (fence == MatrixFence.None) return table.toString()
        return "<mrow><mo fence=\"true\">${fence.left}</mo>$table<mo fence=\"true\">${fence.right}</mo></mrow>"
    }

    private fun atom(depth: Int): String? {
        if (cursor >= source.length) return null
        val c = source[cursor++]
        return when {
            c == '{' -> row(depth + 1)
            c.isLetter() -> "<mi>$c</mi>"
            c.isDigit() -> "<mn>$c</mn>"
            c in "+-=()[]/.,<>!" -> "<mo>${if (c == '-') "−" else c.toString().escaped()}</mo>"
            c == '\\' -> {
                if (take(',')) return "<mtext>\u2009</mtext>"
                val start = cursor
                while (cursor < source.length && source[cursor].isLetter()) cursor++
                val name = source.substring(start, cursor)
                mathOperators[name]?.let { return "<mo>$it</mo>" }
                mathSymbols[name]?.let { return "<mi mathvariant=\"normal\">$it</mi>" }
                when (name) {
                    "begin" -> matrix(depth)
                    "quad", "qquad" -> "<mspace width=\"${if (name == "quad") 1 else 2}em\"/>"
                    "mathbb" -> {
                        if (!take('{')) return null
                        val begin = cursor
                        while (cursor < source.length && source[cursor].isLetterOrDigit()) cursor++
                        val letters = source.substring(begin, cursor)
                        if (letters.isEmpty() || !take('}')) return null
                        "<mi mathvariant=\"double-struck\">$letters</mi>"
                    }
                    "sqrt" -> if (take('{')) "<msqrt>${row(depth + 1) ?: return null}</msqrt>" else null
                    "frac" -> {
                        if (!take('{')) return null
                        val top = row(depth + 1) ?: return null
                        if (!take('{')) return null
                        "<mfrac>$top${row(depth + 1) ?: return null}</mfrac>"
                    }
                    else -> null
                }
            }
            else -> null
        }
    }
}
