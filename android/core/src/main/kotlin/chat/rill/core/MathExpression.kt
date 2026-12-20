package chat.rill.core

import org.jsoup.nodes.Element

/** Render only the presentation tree. The annotation remains the selectable,
 * copyable source; neither TeX nor the hidden KaTeX HTML is executable input. */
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
}

internal fun Element.mathExpression(): MathExpression? {
    val math = selectFirst(".katex-mathml math") ?: children().singleOrNull { it.normalName() == "math" } ?: return null
    val semantics = math.children().singleOrNull()?.takeIf { it.normalName() == "semantics" } ?: return null
    val annotation = semantics.children().singleOrNull { it.normalName() == "annotation" && it.attr("encoding") == "application/x-tex" }
        ?: return null
    val source = annotation.wholeText().takeIf { it.isNotBlank() } ?: return null
    val display = math.attr("display") == "block" || parent()?.hasClass("katex-display") == true
    val root = semantics.children().singleOrNull { it !== annotation }
    val layout = if (root == null || source.length > 4096) null else MathReader().read(root)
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
private class MathReader {
    private var remaining = 192
    private var letters = 1024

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
        val children = element.children().map { read(it, depth + 1) ?: return null }
        return when (tag) {
            // KaTeX elides grouping braces around a single term. Keep the same
            // layout for local TeX and for MathML with redundant wrappers.
            "mrow" -> children.singleOrNull() ?: MathNode.Row(children)
            "mspace" -> {
                val width = element.attr("width").takeIf { it.endsWith("em") }?.dropLast(2)?.toFloatOrNull() ?: return null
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
}
