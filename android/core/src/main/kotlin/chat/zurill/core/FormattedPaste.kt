package chat.zurill.core

import java.net.URI
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode

private val whitespaceRun = Regex("\\s+")
private val tickRun = Regex("`+")

/** Use only the clipboard representations supplied with the explicit paste gesture. */
fun Selection.formattedPaste(plain: String, html: String? = null): LinkPaste? {
    if (plain.isBlank() || plain.length > 65_536 || text.inCode(start) || text.insideLink(start) || text.getOrNull(start - 1) == '\\') return null
    val literal = insert(plain)
    if (html != null && html.length in 1..131_072) {
        pasteFormula(html, plain)?.let { return it }
        val body = Jsoup.parseBodyFragment(html).body()
        body.select("script,style,template,meta,head,[hidden],[aria-hidden=true]").remove()
        if (body.selectFirst("img,svg,video,iframe,math,input,.katex") == null && body.allElements.size <= 4096) {
            val table = body.select("table").singleOrNull()
            if (table != null && table.text() == body.text()) {
                val cells = table.select("tr").map { row -> row.children().map { it.text() } }
                if (table.selectFirst("[rowspan],[colspan],table table") == null && cells.flatten().joinToString("").compact() == plain.compact())
                    spreadsheet(cells)?.let { return LinkPaste(literal, it) }
            } else if (table == null && body.wholeText().compact() == plain.compact()) {
                val formatted = ClipboardMarkdown().render(body)?.trim()
                if (!formatted.isNullOrBlank() && formatted != plain) {
                    val content = if ('\n' in formatted || body.selectFirst("ul,ol,pre,blockquote") != null) blockPaste(formatted) else insert(formatted)
                    if (content != literal) return LinkPaste(literal, content)
                }
            }
        }
    }
    return spreadsheetPaste(plain)
}

private fun String.compact() = filterNot { it.isWhitespace() }

fun Selection.spreadsheetPaste(plain: String): LinkPaste? {
    if ('\t' !in plain || plain.length > 65_536 || plain.isBlank() || text.inCode(start) || text.insideLink(start)) return null
    val cells = plain.trimEnd('\r', '\n').lines().map { it.split('\t') }
    if (cells.any { it.size != cells.first().size }) return null
    return spreadsheet(cells)?.let { LinkPaste(insert(plain), it) }
}

private fun Selection.spreadsheet(rows: List<List<String>>): Selection? {
    val width = rows.firstOrNull()?.size ?: return null
    if (width !in 2..100 || rows.size * width > 2500 || rows.any { it.size != width }) return null
    val data = rows.joinToString("\n") { it.joinToString("\t") }
    val next = insert(data)
    return Selection(next.text, start, next.start).format(Format.Table)
}

private fun Selection.blockPaste(value: String) = insert(buildString {
    if (start > 0 && text[start - 1] != '\n') append('\n')
    append(value)
    if (end < text.length && text[end] != '\n') append('\n')
})

private class ClipboardMarkdown {
    private var styled = false
    private var unsupported = false

    fun render(body: Element): String? {
        val result = content(body, 0)
        return result.takeIf { styled && !unsupported }
    }

    private fun content(node: Element, depth: Int): String = node.childNodes().joinToString("") { render(it, depth + 1) }

    private fun render(node: Node, depth: Int): String {
        if (depth > 32) { unsupported = true; return "" }
        if (node is TextNode) return node.wholeText.replace(whitespaceRun, " ")
        if (node !is Element) return ""
        val tag = node.normalName()
        fun children() = content(node, depth)
        fun style(marker: String): String {
            styled = true
            val inner = children()
            if (inner.isBlank()) return inner
            return inner.takeWhile { it.isWhitespace() } + marker + inner.trim() + marker + inner.takeLastWhile { it.isWhitespace() }
        }
        return when (tag) {
            "b", "strong" -> style("**")
            "em", "i" -> style("*")
            "s", "strike", "del" -> style("~~")
            "br" -> "\n"
            "div", "p" -> children().trim() + if (tag == "p") "\n\n" else "\n"
            "a" -> {
                val label = children()
                val href = node.attr("href").trim()
                val uri = runCatching { URI(href) }.getOrNull()
                if (uri?.scheme?.lowercase() !in setOf("http", "https") || uri?.host == null || uri.userInfo != null || label.isBlank() || href == label) label
                else {
                    styled = true
                    val title = label.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
                    "[$title](${href.replace("(", "%28").replace(")", "%29")})"
                }
            }
            "code", "pre", "blockquote" -> {
                styled = true
                val value = if (tag == "blockquote") children().trim() else node.wholeText().trimEnd('\n')
                val width = (tickRun.findAll(value).maxOfOrNull { it.value.length } ?: 0) + 1
                if (tag == "code" && width == 1 && '\n' !in value) "`$value`"
                else {
                    val fence = "`".repeat(maxOf(3, width))
                    val kind = if (tag == "blockquote") "quote" else ""
                    "\n$fence$kind\n$value\n$fence\n"
                }
            }
            "ol", "ul" -> {
                styled = true
                var index = node.attr("start").toIntOrNull()?.takeIf { it in 1..99999 } ?: 1
                node.children().joinToString("\n", prefix = "\n", postfix = "\n") { item ->
                    if (item.normalName() != "li") unsupported = true
                    val marker = if (tag == "ol") "${index++}. " else "* "
                    marker + content(item, depth + 1).trim().replace("\n", "\n    ")
                }
            }
            else -> children()
        }
    }
}
