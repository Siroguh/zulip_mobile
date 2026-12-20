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
    val math = selectFirst(".katex-mathml math") ?: return null
    val semantics = math.children().singleOrNull()?.takeIf { it.normalName() == "semantics" } ?: return null
    val annotation = semantics.children().singleOrNull { it.normalName() == "annotation" && it.attr("encoding") == "application/x-tex" }
        ?: return null
    val source = annotation.wholeText().takeIf { it.isNotBlank() } ?: return null
    val display = math.attr("display") == "block" || parent()?.hasClass("katex-display") == true
    val root = semantics.children().singleOrNull { it !== annotation }
    val layout = if (root == null || source.length > 4096) null else MathReader().read(root)
    return MathExpression(source, display, layout)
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
            if (variant !in setOf("", "normal", "italic")) return null
            return MathNode.Glyph(text, variant == "italic" || tag == "mi" && variant.isEmpty() && text.length == 1, tag == "mo")
        }
        if (element.textNodes().any { !it.isBlank }) return null
        val children = element.children().map { read(it, depth + 1) ?: return null }
        return when (tag) {
            "mrow" -> MathNode.Row(children)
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
