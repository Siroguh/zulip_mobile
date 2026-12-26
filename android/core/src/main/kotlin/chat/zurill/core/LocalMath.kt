package chat.zurill.core

/** Local producer for the same MathML subset the native client displays.
 * Leave unfamiliar TeX intact so a preview never silently changes the expression. */
internal fun localMath(source: String, display: Boolean): String {
    val mode = if (display) " display=\"block\"" else ""
    val body = if (source.length <= MAX_MATH_SOURCE) LocalFormula(source, display).row(0) else null
    val math = "<span class=\"katex\"><span class=\"katex-mathml\"><math xmlns=\"http://www.w3.org/1998/Math/MathML\"$mode>" +
        "<semantics>${body.orEmpty()}<annotation encoding=\"application/x-tex\">${source.escaped()}</annotation></semantics></math></span></span>"
    return if (display) "<span class=\"katex-display\">$math</span>" else math
}

private val mathOperators = mapOf("cdot" to "⋅", "times" to "×", "sum" to "∑", "prod" to "∏", "int" to "∫",
    "oint" to "∮", "cdots" to "⋯", "ldots" to "…", "in" to "∈", "notin" to "∉", "le" to "≤", "ge" to "≥",
    "leq" to "≤", "geq" to "≥", "neq" to "≠", "pm" to "±", "to" to "→", "approx" to "≈")
private val mathSymbols = mapOf("infty" to "∞", "forall" to "∀", "exists" to "∃", "partial" to "∂", "nabla" to "∇")

private class LocalFormula(private val source: String, private val display: Boolean) {
    private enum class Cell { Matrix, Left, Right, Center }
    private var cursor = 0
    private var atoms = MAX_MATH_NODES
    private fun skipSpaces() {
        while (source.getOrNull(cursor)?.isWhitespace() == true) cursor++
    }
    private fun take(c: Char): Boolean {
        if (source.getOrNull(cursor) != c) return false
        cursor++
        return true
    }

    fun row(depth: Int): String? = row(depth, null)

    private fun row(depth: Int, cell: Cell?): String? {
        if (depth > 12) return null
        val items = StringBuilder()
        while (cursor < source.length && source[cursor] != '}') {
            if (source[cursor].isWhitespace()) { cursor++; continue }
            if (cell != null && (source[cursor] == '&' || source.startsWith("\\\\", cursor) || source.startsWith("\\end{", cursor))) break
            if (cell != null && cell != Cell.Matrix && (source.startsWith("\\notag", cursor) ||
                source.startsWith("\\nonumber", cursor) || source.startsWith("\\tag", cursor))) break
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
        if (cell != null) {
            if (items.isEmpty() && cell != Cell.Left) return null
            // KaTeX starts the right side with an empty group before the relation.
            if (cell == Cell.Right) items.insert(0, "<mrow></mrow>")
        } else if (depth == 0 && cursor < source.length || depth > 0 && !take('}')) return null
        return "<mrow>$items</mrow>"
    }

    private fun table(depth: Int): String? {
        val fence = MatrixFence.entries.find { source.startsWith("{${it.environment}}", cursor) }
        val environment = fence?.environment ?: listOf("aligned", "gathered", "align*", "align", "gather", "gather*", "equation", "equation*")
            .find { source.startsWith("{$it}", cursor) } ?: return null
        val standalone = fence == null && environment != "aligned" && environment != "gathered"
        if (standalone && (!display || depth != 0 || source.substring(0, cursor).trim() != "\\begin")) return null
        val single = environment.startsWith("equation")
        val centered = single || environment.startsWith("gather")
        cursor += environment.length + 2
        skipSpaces()
        if (fence == null && source.getOrNull(cursor) == '[') return null
        val end = "\\end{$environment}"
        val body = StringBuilder()
        val cells = StringBuilder()
        var columns = 0
        var rows = 1
        var count = 0
        while (true) {
            if (rows > MAX_GRID_SIDE || columns >= MAX_GRID_SIDE || ++count > MAX_GRID_CELLS) return null
            val cell = when {
                fence != null -> Cell.Matrix
                centered -> Cell.Center
                columns % 2 == 0 -> Cell.Left
                else -> Cell.Right
            }
            val value = row(depth + 1, cell) ?: return null
            val content = if (single) """<mstyle scriptlevel="0" displaystyle="true">$value</mstyle>""" else value
            cells.append("<mtd>$content</mtd>")
            columns++
            if (take('&')) {
                if (centered) return null
                continue
            }
            var numbered = standalone && !environment.endsWith('*')
            if (standalone) {
                val suppress = listOf("\\notag", "\\nonumber").find { source.startsWith(it, cursor) }
                val tag = equationTag.matchAt(source, cursor)
                if (suppress != null) { cursor += suppress.length; numbered = false }
                if (tag != null) { cursor += tag.value.length; numbered = true }
                skipSpaces()
            }
            body.append("<mtr>")
            if (numbered) body.append("""<mtd class="mtr-glue"></mtd>""")
            body.append(cells)
            if (numbered) body.append("""<mtd class="mtr-glue"></mtd><mtd class="mml-eqn-num"></mtd>""")
            body.append("</mtr>")
            when {
                source.startsWith("\\\\", cursor) -> {
                    if (single) return null
                    cursor += 2
                    // A row-spacing option is not a cell containing a bracketed value.
                    skipSpaces()
                    if (source.getOrNull(cursor) == '[') return null
                    if (fence == null && source.startsWith(end, cursor)) {
                        cursor += end.length
                        break
                    }
                    rows++
                    cells.clear()
                    columns = 0
                }
                source.startsWith(end, cursor) -> { cursor += end.length; break }
                else -> return null
            }
        }
        body.append("</mtable>")
        if (fence == null) {
            if (standalone && source.substring(cursor).isNotBlank()) return null
            if (single) return """<mtable rowspacing="0.16em" columnspacing="1em">$body"""
            if (centered) return """<mtable rowspacing="0.25em" columnalign="center" columnspacing="0em">$body"""
            if (columns % 2 != 0) return null
            val alignment = alignedColumns(columns / 2)
            val spacing = alignedSpacing(columns / 2)
            return """<mtable rowspacing="0.25em" columnalign="$alignment" columnspacing="$spacing">$body"""
        }
        val table = "<mtable>$body"
        if (fence == MatrixFence.None) return table
        if (fence == MatrixFence.Cases) return """<mrow><mo fence="true">{</mo><mtable rowspacing="0.36em" columnalign="left left" columnspacing="1em">$body</mrow>"""
        return "<mrow><mo fence=\"true\">${fence.left}</mo>$table<mo fence=\"true\">${fence.right}</mo></mrow>"
    }

    private fun atom(depth: Int): String? {
        if (cursor >= source.length || --atoms < 0) return null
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
                    "begin" -> table(depth)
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
