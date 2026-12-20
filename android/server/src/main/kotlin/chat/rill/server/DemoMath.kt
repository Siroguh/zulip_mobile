package chat.rill.server

/** Small demo-only producer for the same MathML subset the native client displays.
 * Leave unfamiliar TeX intact so a preview never silently changes the expression. */
internal fun demoMath(source: String, display: Boolean): String {
    val mode = if (display) " display=\"block\"" else ""
    val body = if (source.length <= 512) DemoFormula(source).row(0) else null
    val math = "<span class=\"katex\"><span class=\"katex-mathml\"><math xmlns=\"http://www.w3.org/1998/Math/MathML\"$mode>" +
        "<semantics>${body.orEmpty()}<annotation encoding=\"application/x-tex\">${source.escaped()}</annotation></semantics></math></span></span>"
    return if (display) "<span class=\"katex-display\">$math</span>" else math
}

private class DemoFormula(private val source: String) {
    private var cursor = 0
    private fun take(c: Char): Boolean {
        if (source.getOrNull(cursor) != c) return false
        cursor++
        return true
    }

    fun row(depth: Int): String? {
        if (depth > 12) return null
        val items = StringBuilder()
        while (cursor < source.length && source[cursor] != '}') {
            if (source[cursor].isWhitespace()) { cursor++; continue }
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
        if (depth == 0 && cursor < source.length || depth > 0 && !take('}')) return null
        return "<mrow>$items</mrow>"
    }

    private fun atom(depth: Int): String? {
        if (cursor >= source.length) return null
        val c = source[cursor++]
        return when {
            c == '{' -> row(depth + 1)
            c.isLetter() -> "<mi>$c</mi>"
            c.isDigit() -> "<mn>$c</mn>"
            c in "+-=()[]/.,<>" -> "<mo>${if (c == '-') "−" else c.toString().escaped()}</mo>"
            c == '\\' -> {
                val start = cursor
                while (cursor < source.length && source[cursor].isLetter()) cursor++
                when (source.substring(start, cursor)) {
                    "cdot" -> "<mo>⋅</mo>"
                    "times" -> "<mo>×</mo>"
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
