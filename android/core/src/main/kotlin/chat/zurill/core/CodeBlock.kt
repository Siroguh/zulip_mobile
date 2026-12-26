package chat.zurill.core

import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

enum class Syntax { Keyword, Type, Function, Literal, Number, Comment, Added, Removed }
data class CodeSpan(val start: Int, val end: Int, val syntax: Syntax?, val match: Boolean = false)

// Only interpret Pygments classes. Code remains plain text, including links inside <pre>.
private fun syntax(token: String) = when (token) {
    "k", "kd", "kn", "kp", "kr", "ow", "nt" -> Syntax.Keyword
    "kt", "nc", "ne", "nn", "nd" -> Syntax.Type
    "nf", "fm", "nb", "bp" -> Syntax.Function
    "s", "sa", "sb", "sc", "dl", "sd", "s1", "s2", "se", "sh", "si", "sx", "sr", "ss" -> Syntax.Literal
    "m", "mb", "mf", "mh", "mi", "il", "mo", "kc", "no" -> Syntax.Number
    "c", "ch", "cm", "cp", "cpf", "c1", "cs" -> Syntax.Comment
    "gi" -> Syntax.Added
    "gd" -> Syntax.Removed
    else -> null
}

internal fun Element.codeBlock(): Block.Code {
    val pre = selectFirst("pre") ?: this
    val language = attr("data-code-language").ifBlank { pre.attr("data-code-language") }
    val text = pre.wholeText().removeSuffix("\n")
    fun block(styles: List<CodeSpan> = emptyList()) = Block.Code(language, text, styles,
        deferDiagram = hasAttr("data-zurill-defer") || pre.hasAttr("data-zurill-defer"))
    if (text.isEmpty() || pre.selectFirst("span[class]") == null) return block()
    val spans = mutableListOf<CodeSpan>()
    var offset = 0
    // Fail back to plain text, never truncate or guess offsets for unusually complex markup.
    fun collect(element: Element, depth: Int, inherited: Syntax?, highlighted: Boolean): Boolean {
        if (depth > 24) return false
        val classes = if (element.normalName() == "span") element.classNames() else emptySet()
        val style = classes.firstNotNullOfOrNull(::syntax) ?: inherited
        val match = highlighted || "highlight" in classes
        for (node in element.childNodes()) when {
            node is TextNode -> {
                val start = offset
                offset += node.wholeText.length
                val end = minOf(text.length, offset)
                if (start >= end || (style == null && !match)) continue
                val last = spans.lastOrNull()
                if (last != null && last.end == start && last.syntax == style && last.match == match) {
                    spans[spans.lastIndex] = last.copy(end = end)
                } else {
                    if (spans.size >= 25_600) return false
                    spans.add(CodeSpan(start, end, style, match))
                }
            }
            node is Element && node.normalName() == "br" -> offset++
            node is Element -> if (!collect(node, depth + 1, style, match)) return false
        }
        return true
    }
    return if (collect(pre, 0, null, false)) block(spans) else block()
}
