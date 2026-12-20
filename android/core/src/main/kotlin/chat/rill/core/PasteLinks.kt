package chat.rill.core

import java.net.URI

/** IMEs and Android's Paste command both supply a replacement to the text field. Accept only
 * a complete insertion at the previous selection, never a partial URL typed character by character. */
fun TopicLinks.formatPaste(before: Selection, after: Selection, state: Workspace, level: Int): Selection? {
    val start = before.start
    val end = after.start
    val text = after.text
    val suffix = before.text.length - before.end
    if (after.end != end || end - start !in 8..65_536 || text.length - end != suffix ||
        !text.regionMatches(0, before.text, 0, start) || !text.regionMatches(end, before.text, before.end, suffix)) return null
    val pasted = text.substring(start, end)
    if ("://" !in pasted || text.inCode(start) || text.getOrNull(start - 1) == '\\') return null
    val line = text.substring(text.lastIndexOf('\n', start - 1) + 1, start)
    if (line.lastIndexOf('[') > line.lastIndexOf(']') || line.lastIndexOf("](") > line.lastIndexOf(')')) return null

    if (before.start != before.end) {
        // Pasting over an existing URL or Markdown should still replace it, not nest links.
        val label = before.text.substring(start, before.end)
        if (label.isBlank() || "://" in label || label.any { it in "\r\n`[]\\" } || pasted.length > LinkTemplate.MAX_URL ||
            pasted.any { it in "()\\" || it.isWhitespace() }) return null
        val uri = runCatching { URI(pasted) }.getOrNull() ?: return null
        if (uri.scheme?.lowercase() !in setOf("http", "https") || uri.host == null || uri.rawUserInfo != null ||
            uri.port != -1 && uri.port !in 1..65535 || uri.rawAuthority.endsWith(':')) return null
        return before.insert("[$label]($pasted)")
    }

    if ("#narrow/" !in pasted && "#topics/" !in pasted) return null
    val range = Selection(text, start, end)
    return range.replaceUrls { url -> shortcut(url, state, level) }
}

/** Walk complete, whitespace-delimited URLs once. Leave code and existing Markdown links alone. */
internal fun Selection.replaceUrls(replacement: (String) -> String?): Selection? {
    val code = CodeCursor(text)
    val result = StringBuilder()
    var cursor = start
    var i = start
    var bracket = false
    while (i < end) {
        if (text[i].isWhitespace()) { i++; continue }
        val from = i
        while (i < end && !text[i].isWhitespace()) i++
        if (code.inside(from)) continue
        val token = text.substring(from, i)
        if ('[' in token || ']' in token) bracket = token.lastIndexOf('[') > token.lastIndexOf(']')
        if (bracket || token.length > LinkTemplate.MAX_URL || text.getOrNull(from - 1)?.isWhitespace() == false ||
            text.getOrNull(i)?.isWhitespace() == false || !token.webUrl()) continue
        val formatted = replacement(token) ?: continue
        result.append(text, cursor, from).append(formatted)
        cursor = i
    }
    if (cursor == start) return null
    return insert(result.append(text, cursor, end).toString())
}
