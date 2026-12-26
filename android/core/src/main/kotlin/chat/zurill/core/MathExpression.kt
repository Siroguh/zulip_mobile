package chat.zurill.core

import org.jsoup.nodes.Element

const val MAX_MATH_SOURCE = 32_768
internal const val MAX_MATH_NODES = 4096
internal const val MAX_GRID_SIDE = 64
internal const val MAX_GRID_CELLS = 1024

/** Native presentation when lossless, plus the selectable TeX for copying
 * and optional local typesetting. Never retain the server's hidden HTML. */
data class MathExpression(val source: String, val display: Boolean, val layout: MathNode?) {
    val markdown: String get() = if (display) {
        val longest = Regex("`+").findAll(source).maxOfOrNull { it.value.length } ?: 0
        val fence = "`".repeat(maxOf(3, longest + 1))
        "${fence}math\n$source\n$fence"
    } else "\$\$$source\$\$"
}

sealed interface MathNode {
    data class Glyph(val text: String, val italic: Boolean, val operator: Boolean) : MathNode
    data class Space(val em: Float) : MathNode
    data class Row(val items: List<MathNode>) : MathNode
    data class Fraction(val top: MathNode, val bottom: MathNode) : MathNode
    data class Radical(val body: MathNode, val index: MathNode?) : MathNode
    data class Scripts(val base: MathNode, val sub: MathNode?, val sup: MathNode?, val stacked: Boolean) : MathNode
    data class Matrix(val rows: List<List<MathNode>>, val fence: MatrixFence) : MathNode
    /** A single column is centered. Other columns meet in right/left pairs.
     * An empty label suppresses the number for that row. */
    data class Aligned(val rows: List<List<MathNode>>, val labels: List<String> = emptyList()) : MathNode
}

enum class MatrixFence(internal val environment: String, internal val left: String, internal val right: String) {
    None("matrix", "", ""), Round("pmatrix", "(", ")"), Square("bmatrix", "[", "]"), Curly("Bmatrix", "{", "}"),
    Single("vmatrix", "∣", "∣"), Double("Vmatrix", "∥", "∥"), Cases("cases", "{", "")
}

internal fun alignedColumns(pairs: Int) = List(pairs) { "right left" }.joinToString(" ")
internal fun alignedSpacing(pairs: Int) = List(pairs) { "0em" }.joinToString(" 1em ")

internal val equationTag = Regex("""\\tag(\*?)\{([A-Za-z0-9.:-]{1,32})\}""")

// MathML has the same empty marker for automatic and explicit labels. Only
// accept simple literal tags when the annotation maps unambiguously to rows.
private fun equationLabels(source: String, numbered: List<Boolean>): List<String>? {
    val lines = if ("\\tag" in source) {
        if ('%' in source || source.indexOf("\\begin{") != source.lastIndexOf("\\begin{")) return null
        source.split("\\\\", limit = numbered.size + 1).takeIf { it.size == numbered.size } ?: return null
    } else null
    var number = 0
    return numbered.mapIndexed { index, show ->
        val line = lines?.get(index).orEmpty()
        when {
            "\\tag" in line -> {
                val match = equationTag.find(line) ?: return null
                if (!show || line.indexOf("\\tag") != match.range.first || line.lastIndexOf("\\tag") != match.range.first) return null
                val (bare, text) = match.destructured
                if (bare.isEmpty()) "($text)" else text
            }
            show -> "(${++number})"
            else -> ""
        }
    }
}

// KaTeX's MathML can omit explicit row gaps. The native layout also cannot
// stretch arbitrary paired delimiters around a multi-level expression.
private val needsTypesetting = Regex("""\\\\\s*\[|\\(?:left|right)(?![A-Za-z])""")

internal fun Element.mathExpression(): MathExpression? {
    val math = selectFirst(".katex-mathml math") ?: children().singleOrNull { it.normalName() == "math" } ?: return null
    val semantics = math.children().singleOrNull()?.takeIf { it.normalName() == "semantics" } ?: return null
    val annotation = semantics.children().singleOrNull { it.normalName() == "annotation" && it.attr("encoding") == "application/x-tex" }
        ?: return null
    val source = annotation.wholeText().takeIf { it.isNotBlank() } ?: return null
    val display = math.attr("display") == "block" || parent()?.hasClass("katex-display") == true
    val root = semantics.children().singleOrNull { it !== annotation }
    val layout = if (root == null || source.length > MAX_MATH_SOURCE || needsTypesetting.containsMatchIn(source)) null
        else MathReader(source, display).read(root)
    return MathExpression(source, display, layout)
}

// Some capitals predate the Mathematical Alphanumeric Symbols block and occupy
// separate code points. A plain or bold R would change the notation.
private fun String.doubleStruck(): String? = buildString {
    for (symbol in this@doubleStruck) appendCodePoint(when (symbol) {
        'C' -> 0x2102
        'H' -> 0x210D
        'N' -> 0x2115
        'P' -> 0x2119
        'Q' -> 0x211A
        'R' -> 0x211D
        'Z' -> 0x2124
        in 'A'..'Z' -> 0x1D538 + (symbol - 'A')
        in 'a'..'z' -> 0x1D552 + (symbol - 'a')
        in '0'..'9' -> 0x1D7D8 + (symbol - '0')
        else -> return null
    })
}

/** Unsupported layout must fall back as a whole: dropping one sign changes the equation. */
private class MathReader(private val source: String, private val display: Boolean) {
    private var remaining = MAX_MATH_NODES
    private var letters = 8192

    fun read(element: Element, depth: Int = 0): MathNode? {
        if (depth > 16 || --remaining < 0) return null
        val tag = element.normalName()
        if (tag in setOf("mi", "mn", "mo", "mtext")) {
            if (element.childrenSize() > 0) return null
            val text = element.wholeText()
            letters -= text.length
            if (letters < 0 || text.isEmpty() || text.any(Char::isISOControl)) return null
            val variant = element.attr("mathvariant")
            if (variant == "double-struck") return MathNode.Glyph(text.doubleStruck() ?: return null, false, tag == "mo")
            if (variant !in setOf("", "normal", "italic")) return null
            return MathNode.Glyph(text, variant == "italic" || tag == "mi" && variant.isEmpty() && text.length == 1, tag == "mo")
        }
        if (element.textNodes().any { !it.isBlank }) return null
        if (tag == "mtable") return table(element, depth, MatrixFence.None)
        if (tag == "mrow" && element.childrenSize() == 2 && element.child(1).normalName() == "mtable" &&
            element.child(0).normalName() == "mo" && element.child(0).attr("fence") == "true" &&
            element.child(0).childrenSize() == 0 && element.child(0).wholeText() == "{") {
            remaining -= 2
            return table(element.child(1), depth + 1, MatrixFence.Cases)
        }
        if (tag == "mrow" && element.childrenSize() == 3 && element.child(1).normalName() == "mtable" &&
            (element.child(0).hasAttr("fence") || element.child(2).hasAttr("fence"))) {
            fun fence(part: Element) = part.takeIf { it.normalName() == "mo" && it.attr("fence") == "true" && it.childrenSize() == 0 }?.wholeText()
            val left = fence(element.child(0))
            val right = fence(element.child(2))
            val shape = MatrixFence.entries.find { it != MatrixFence.None && it.left == left && it.right == right } ?: return null
            remaining -= 3
            return table(element.child(1), depth + 1, shape)
        }
        if (element.childrenSize() > remaining) return null
        val children = element.children().map { read(it, depth + 1) ?: return null }
        return when (tag) {
            // KaTeX elides grouping braces around a single term. Keep the same
            // layout for local TeX and for MathML with redundant wrappers.
            "mrow" -> children.singleOrNull() ?: MathNode.Row(children)
            "mspace" -> {
                val width = element.attr("width").takeIf { it.length <= 32 && it.endsWith("em") }?.dropLast(2)?.toFloatOrNull() ?: return null
                if (width in 0f..4f && children.isEmpty()) MathNode.Space(width) else null
            }
            "mfrac" -> if (children.size == 2 && !element.hasAttr("linethickness")) MathNode.Fraction(children[0], children[1]) else null
            "msqrt" -> if (children.isNotEmpty()) MathNode.Radical(MathNode.Row(children), null) else null
            "mroot" -> if (children.size == 2) MathNode.Radical(children[0], children[1]) else null
            "msup", "msub", "msubsup", "mover", "munder", "munderover" -> {
                if (element.attr("accent") == "true" || element.attr("accentunder") == "true") return null
                val sub = tag.contains("sub") || tag.contains("under")
                val sup = tag.contains("sup") || tag.contains("over")
                if (children.size != (if (sub && sup) 3 else 2)) return null
                MathNode.Scripts(children.first(), children[1].takeIf { sub }, children.last().takeIf { sup }, !tag.startsWith("ms"))
            }
            else -> null
        }
    }

    // KaTeX adds three empty cells around a numbered row. Never drop a malformed
    // marker, a custom layout or a nonempty cell to make the grid rectangular.
    private fun table(table: Element, depth: Int, fence: MatrixFence): MathNode? {
        if (table.childrenSize() !in 1..MAX_GRID_SIDE || table.textNodes().any { !it.isBlank } ||
            table.attributes().any { it.key !in setOf("columnalign", "rowspacing", "columnspacing") }) return null
        fun Element.plain(tag: String) = normalName() == tag && attributes().size() == 0 && textNodes().all { it.isBlank }
        fun Element.marker(name: String) = normalName() == "mtd" && attributes().size() == 1 && attr("class") == name &&
            childrenSize() == 0 && textNodes().all { it.isBlank }
        val numbered = mutableListOf<Boolean>()
        val cells = table.children().map { row ->
            if (!row.plain("mtr") || row.childrenSize() !in 1..(MAX_GRID_SIDE + 3) || --remaining < 0) return null
            val tagged = row.child(0).marker("mtr-glue")
            numbered.add(tagged)
            if (!tagged) row.children().toList() else {
                val count = row.childrenSize()
                if (!display || count < 4 || !row.child(count - 2).marker("mtr-glue") ||
                    !row.child(count - 1).marker("mml-eqn-num")) return null
                remaining -= 3
                row.children().subList(1, count - 2)
            }
        }
        val columns = cells.first().size
        if (columns !in 1..MAX_GRID_SIDE || columns * table.childrenSize() > MAX_GRID_CELLS) return null
        val alignment = table.attr("columnalign")
        val aligned = alignment.startsWith("right")
        val spacing = table.attr("columnspacing")
        val gap = table.attr("rowspacing")
        val centered = fence == MatrixFence.None && columns == 1 &&
            (alignment == "center" && spacing == "0em" && gap == "0.25em" ||
                alignment.isEmpty() && spacing == "1em" && gap == "0.16em" && cells.size == 1 &&
                cells.first().first().children().singleOrNull()?.attr("displaystyle") == "true")
        if (fence == MatrixFence.Cases) {
            if (columns != 2 || alignment != "left left" || gap != "0.36em" || spacing != "1em") return null
        } else if (aligned) {
            if (fence != MatrixFence.None || columns % 2 != 0 || alignment != alignedColumns(columns / 2) ||
                spacing != alignedSpacing(columns / 2) || gap != "0.25em") return null
        } else if (alignment.isNotEmpty() && alignment != "center" && alignment != List(columns) { "center" }.joinToString(" ")) return null
        val rows = cells.map { row ->
            if (row.size != columns) return null
            row.map { cell ->
                if (!cell.plain("mtd") || --remaining < 0) return null
                val value = cell.children().singleOrNull() ?: return null
                cellValue(value, depth + 3, aligned || centered) ?: return null
            }
        }
        if (!aligned && !centered) return if (numbered.any { it }) null else MathNode.Matrix(rows, fence)
        val labels = if (numbered.none { it }) emptyList() else equationLabels(source, numbered) ?: return null
        return MathNode.Aligned(rows, labels)
    }

    private fun cellValue(value: Element, depth: Int, aligned: Boolean): MathNode? {
        if (value.normalName() != "mstyle") return read(value, depth)
        if (value.attr("scriptlevel") != "0" || value.attr("displaystyle") != aligned.toString() ||
            value.attributes().size() != 2 || value.textNodes().any { !it.isBlank } || --remaining < 0) return null
        return read(value.children().singleOrNull() ?: return null, depth + 1)
    }
}
