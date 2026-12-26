package chat.zurill.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

/** Only convert a single complete KaTeX fragment. For mixed selections keep the
 * platform's plain text, including everything outside the formula. */
fun Selection.pasteFormula(html: String, plain: String): LinkPaste? {
    if (html.length !in 1..65_536 || plain.length !in 1..65_536 || "katex" !in html ||
        text.inCode(start) || text.insideLink(start) || text.getOrNull(start - 1) == '\\') return null
    val body = Jsoup.parseBodyFragment(html).body()
    val latex = body.select(".katex").singleOrNull() ?: return null
    if (latex.children().any { it.normalName() != "math" && !it.hasClass("katex-mathml") && !it.hasClass("katex-html") } ||
        latex.textNodes().any { !it.isBlank }) return null
    body.select("meta[charset]").remove()
    var child: Element = latex
    while (child !== body) {
        val wrapper = child.parent() ?: return null
        if (wrapper.childrenSize() != 1 || wrapper.textNodes().any { !it.isBlank }) return null
        child = wrapper
    }
    if (latex.select("math").size != 1 || latex.select("annotation").size != 1) return null
    val formula = latex.mathExpression() ?: return null
    val source = formula.source
    if (source.length > MAX_MATH_SOURCE || source.any { it.isISOControl() && it !in "\t\n" }) return null
    val block = formula.display || '\n' in source || '$' in source || source.endsWith('\\') || text.getOrNull(end) == '$' ||
        text.getOrNull(start - 1)?.let { !it.isWhitespace() && it !in "'\"({[<" } == true
    val markdown = formula.copy(display = block).markdown
    val replacement = if (!block) markdown else buildString {
        if (start > 0 && text[start - 1] != '\n') append('\n')
        append(markdown)
        if (text.getOrNull(end) != '\n') append('\n')
    }
    return LinkPaste(insert(plain), insert(replacement))
}
