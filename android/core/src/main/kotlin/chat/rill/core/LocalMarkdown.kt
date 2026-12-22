package chat.rill.core

import java.time.OffsetDateTime

// Used only for immediate local display and the demo. Zulip's HTML replaces this on delivery.
internal fun String.escaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
// Match code, links, mentions and math as units so their contents cannot close an outer style.
private val token = Regex("""`([^`]+)`|<time:([^>]+)>|!?\[([^\]]*)]\(((?:https?://|/?user_uploads/|/?#narrow/)[^\s)]+)(?:\s+(?:"[^"]*"|'[^']*'))?\)|\\([\\`*~])|(\*+)|(~{2,})|(?<![^\s'"({\[<])@(_?)(?:\*\*([^*|]+)(?:\|(\d+))?\*\*|\*([^*]+)\*)|(?<![^\s'"({/<])#\*\*([^*>]+)(?:>([^*]*?)(?:@([0-9]+))?)?\*\*|\$\$(.+?)\$\$|(?<!\S)((?:https://[^/\s]+/|/)?user_uploads/\S+)""")

private data class EmphasisOpening(val offset: Int, val marker: Char, var width: Int)

/** Leave openers literal until paired. Closing from the inside out keeps earlier offsets valid,
 * including when the editor's triple asterisks close two styles at different positions. */
private fun StringBuilder.emphasis(line: String, match: MatchResult, stack: MutableList<EmphasisOpening>) {
    val marker = match.value.first()
    var width = match.value.length
    if (width > 3 || marker == '~' && width != 2) {
        append(match.value)
        return
    }
    if (line.getOrNull(match.range.first - 1)?.isWhitespace() == false) {
        while (width > 0) {
            val open = stack.lastOrNull() ?: break
            if (open.marker != marker || (open.width != width && open.width != 3 && width != 3)) break
            val used = minOf(open.width, width, 2)
            val tag = if (marker == '~') "del" else if (used == 2) "strong" else "em"
            open.width -= used
            width -= used
            val start = open.offset + open.width
            replace(start, start + used, "<$tag>")
            append("</$tag>")
            if (open.width == 0) stack.removeAt(stack.lastIndex)
        }
    }
    if (width == 0) return
    // Keep even double-style openers below the native reader's inline depth limit.
    if (stack.size < 12 && line.getOrNull(match.range.last + 1)?.isWhitespace() == false) {
        stack.add(EmphasisOpening(length, marker, width))
    }
    append(match.value.take(width))
}

private val emojiToken = Regex(""":([\p{L}0-9_+-]+):""")
// Match Zulip's token boundaries. Translate to Unicode before escaping HTML, never into custom shortcodes.
private val emoticonNames = mapOf(":)" to "slight_smile", "(:" to "slight_smile", ":(" to "frown", "<3" to "heart",
    ":|" to "neutral", ":/" to "confused", ";)" to "wink", ":D" to "smile", ":o" to "open_mouth", ":O" to "open_mouth",
    ":p" to "stuck_out_tongue", ":P" to "stuck_out_tongue")
private const val terminal = ",.;?!()\\[\\] \"'\\n\\t"
private val emoticon = Regex("(?<![^$terminal])(?:${emoticonNames.keys.joinToString("|", transform = Regex::escape)})(?![^$terminal])")

private fun inlineMarkdown(line: String, directory: Collection<UserGroup>, custom: Map<String, CustomEmoji>, shortcuts: LinkShortcuts,
                       emoticons: Boolean, imagePreviews: Boolean, channelLink: (String, String?) -> String?): String = buildString {
    fun translate(text: String) = if (!emoticons) text else emoticon.replace(text) {
        EmojiIndex.glyph(emoticonNames.getValue(it.value)) ?: it.value
    }
    fun withEmoji(text: String) = emojiToken.replace(translate(text).escaped()) { match ->
        val name = match.groupValues[1]
        val item = custom[name] ?: return@replace EmojiIndex.glyph(name) ?: match.value
        "<img class=\"emoji\" alt=\"${match.value}\" src=\"${item.source.escaped()}\">"
    }
    fun plain(text: String) = buildString {
        var start = 0
        for (link in shortcuts.links(text)) {
            append(withEmoji(text.substring(start, link.start)))
            append("<a href=\"${link.url.escaped()}\">${text.substring(link.start, link.end).escaped()}</a>")
            start = link.end
        }
        append(withEmoji(text.substring(start)))
    }
    val styles = mutableListOf<EmphasisOpening>()
    var cursor = 0
    for (match in token.findAll(line)) {
        append(plain(line.substring(cursor, match.range.first)))
        val groups = match.groupValues
        when {
            groups[1].isNotEmpty() -> append("<code>${groups[1].escaped()}</code>")
            groups[2].isNotEmpty() -> {
                val instant = runCatching { OffsetDateTime.parse(groups[2]).toInstant() }.getOrNull()
                if (instant == null) append(match.value.escaped()) else append("<time datetime=\"$instant\">$instant</time>")
            }
            groups[4].isNotEmpty() -> {
                val url = groups[4].escaped()
                val file = uploadLink(groups[4], "")
                val provider = gifProvider(groups[4])
                val label = groups[3].ifBlank { file?.name ?: provider?.let { "${it.label} GIF" } ?: groups[4] }.escaped()
                if (imagePreviews && file?.isImage == true) {
                    val thumbnail = "/user_uploads/thumbnail/${file.url.removePrefix("/user_uploads/").escaped()}/840x560.webp"
                    append("<img class=\"inline-image\" alt=\"$label\" data-original-src=\"$url\" src=\"$thumbnail\">")
                } else if (imagePreviews && provider != null) {
                    append("<img class=\"inline-image\" alt=\"$label\" data-original-src=\"$url\" src=\"$url\">")
                } else append("<a href=\"$url\">$label</a>")
            }
            groups[5].isNotEmpty() -> append(groups[5])
            groups[6].isNotEmpty() || groups[7].isNotEmpty() -> emphasis(line, match, styles)
            groups[15].isNotEmpty() -> append(localMath(groups[15], display = false))
            groups[16].isNotEmpty() -> {
                // Preserve the entire bare address (including query and fragment) as
                // text and target. The workspace validates the origin before preview.
                val url = groups[16].escaped()
                append("<a href=\"$url\">$url</a>")
            }
            groups[12].isNotEmpty() -> {
                val name = groups[12]
                val topic = match.groups[13]?.value
                val id = match.groups[14]?.value
                val fragment = channelLink(name, topic)
                if (fragment == null) append(match.value.escaped()) else {
                    val url = if (id == null) fragment else fragment.substringBefore("/with/") + "/near/$id"
                    append("<a href=\"/${url.escaped()}\">#${name.escaped()}")
                    if (topic != null) append(" &gt; ${topic.escaped().ifEmpty { "<em>general chat</em>" }}")
                    if (id != null) append(" @ 💬")
                    append("</a>")
                }
            }
            else -> {
                val group = groups[11].isNotEmpty()
                val name = if (group) groups[11] else groups[9]
                val id = if (group) directory.find { it.name == name && !it.inactive && !it.system }?.id else groups[10].toLongOrNull()
                val kind = if (group) "user-group" else "user"
                val prefix = if (groups[8].isEmpty()) "@" else ""
                if (id == null && (group || name !in listOf("all", "topic", "everyone", "channel", "stream"))) append(match.value.escaped())
                else if (id == null && name == "topic") append("<span class=\"topic-mention\">${prefix}topic</span>")
                else append("<span class=\"$kind-mention\" data-$kind-id=\"${id ?: "*"}\">$prefix${name.escaped()}</span>")
            }
        }
        cursor = match.range.last + 1
    }
    append(plain(line.substring(cursor)))
}

private val listItem = Regex("""^([ \t]*)(?:[-+*]|([0-9]+)\.) """)
private val quotePrefix = Regex("""^ {0,3}>(?:[ \t]|$)""")

private fun String.sectionBreak(): Boolean {
    val marker = firstOrNull { it != ' ' && it != '\t' } ?: return false
    if (marker !in "-*_") return false
    var count = 0
    for (c in this) when (c) {
        marker -> count++
        ' ', '\t' -> Unit
        else -> return false
    }
    return count >= 3
}

/** Consecutive items share an HTML list, so its first number sets the offset
 * and nested lists do not renumber the surrounding items. */
private fun StringBuilder.markdownList(lines: List<String>, start: Int, inline: (String) -> String): Int {
    val levels = mutableListOf<String>()
    fun close() { append("</li></${levels.removeAt(levels.lastIndex)}>") }
    var i = start
    while (i < lines.size) {
        val line = lines[i]
        val match = listItem.find(line) ?: break
        if (line.sectionBreak()) break
        val (indent, number) = match.destructured
        val depth = minOf(indent.replace("\t", "  ").length / 2, levels.size, 6)
        val tag = if (number.isEmpty()) "ul" else "ol"
        while (levels.size > depth + 1) close()
        if (levels.size > depth && levels.last() != tag) close()
        if (levels.size == depth) {
            levels.add(tag)
            append(if (tag == "ol") "<ol start=\"$number\">" else "<ul>")
        } else append("</li>")
        append("<li>${inline(line.drop(match.value.length))}")
        i++
    }
    while (levels.isNotEmpty()) close()
    return i
}

private val divider = Regex(":?-{3,}:?")

private fun tableCells(line: String): List<String> {
    val input = line.trim().removePrefix("|")
    val cells = mutableListOf<String>()
    val cell = StringBuilder()
    var index = 0
    while (index < input.length) {
        val char = input[index++]
        when {
            char == '|' -> { cells.add(cell.toString().trim()); cell.clear() }
            char == '\\' && (input.getOrNull(index) == '|' || input.getOrNull(index) == '\\') -> cell.append(input[index++])
            else -> cell.append(char)
        }
    }
    if (cell.isNotEmpty()) cells.add(cell.toString().trim())
    return cells
}

/** Recognize the composer's pipe tables without treating shell pipelines as tables. */
private fun StringBuilder.markdownTable(lines: List<String>, start: Int, inline: (String) -> String, before: () -> Unit): Int? {
    val header = lines.getOrNull(start)?.takeIf { '|' in it } ?: return null
    val separator = lines.getOrNull(start + 1)?.takeIf { '|' in it } ?: return null
    val labels = tableCells(header)
    val rules = tableCells(separator)
    if (labels.isEmpty() || labels.size != rules.size || !rules.all(divider::matches)) return null
    val attributes = rules.map { rule ->
        when {
            rule.startsWith(':') && rule.endsWith(':') -> " style=\"text-align: center;\""
            rule.startsWith(':') -> " style=\"text-align: left;\""
            rule.endsWith(':') -> " style=\"text-align: right;\""
            else -> ""
        }
    }
    fun row(cells: List<String>, tag: String) {
        append("<tr>")
        for ((column, cell) in cells.withIndex()) append("<$tag${attributes.getOrNull(column).orEmpty()}>${inline(cell)}</$tag>")
        append("</tr>")
    }
    before()
    append("<table><thead>")
    row(labels, "th")
    append("</thead><tbody>")
    var index = start + 2
    while (index < lines.size && '|' in lines[index]) row(tableCells(lines[index++]), "td")
    append("</tbody></table>")
    return index
}

fun localMarkdown(text: String, groups: Collection<UserGroup> = emptyList(), custom: Map<String, CustomEmoji> = emptyMap(),
                          shortcuts: LinkShortcuts = LinkShortcuts(emptyList()), emoticons: Boolean = false,
                          defaultCode: String = "", imagePreviews: Boolean = true,
                          channelLink: (String, String?) -> String? = { _, _ -> null }): String = buildString {
    fun spans(line: String) = inlineMarkdown(line, groups, custom, shortcuts, emoticons, imagePreviews, channelLink)
    markdownBlocks(text.lines(), defaultCode, ::spans, 0)
}

private fun StringBuilder.markdownBlocks(lines: List<String>, defaultCode: String, spans: (String) -> String, depth: Int) {
    // Leave room for lists inside the native reader's block depth limit.
    if (depth > 6) {
        append("<p>${lines.joinToString("<br>", transform = spans)}</p>")
        return
    }
    val paragraph = mutableListOf<String>()
    fun flush() {
        if (paragraph.isEmpty()) return
        append("<p>")
        paragraph.joinTo(this, "<br>", transform = spans)
        append("</p>")
        paragraph.clear()
    }
    fun quote(content: List<String>) {
        append("<blockquote>")
        markdownBlocks(content, defaultCode, spans, depth + 1)
        append("</blockquote>")
    }
    var i = 0
    while (i < lines.size) {
        val line = lines[i++]
        val ticks = line.takeWhile { (it == '`' || it == '~') && it == line.first() }
        when {
            line.isBlank() -> flush()
            ticks.length >= 3 -> {
                flush()
                val kind = line.drop(ticks.length).trim()
                val start = i
                while (i < lines.size && lines[i].trimEnd() != ticks) i++
                val content = lines.subList(start, i)
                i++
                when (kind.substringBefore(' ')) {
                    "math", "latex" -> append("<p>${localMath(content.joinToString("\n"), display = true)}</p>")
                    "spoiler" -> {
                        append("<div class=\"spoiler-block\"><div class=\"spoiler-header\"><p>")
                        append(spans(kind.substringAfter(' ', "")))
                        append("</p></div><div class=\"spoiler-content\" aria-hidden=\"true\">")
                        markdownBlocks(content, defaultCode, spans, depth + 1)
                        append("</div></div>")
                    }
                    "quote" -> quote(content)
                    else -> {
                        val language = CodeLanguages.name(kind.substringBefore(' ').ifEmpty { defaultCode }).escaped()
                        append("<pre data-code-language=\"$language\"><code>${content.joinToString("\n").escaped()}\n</code></pre>")
                    }
                }
            }
            line.sectionBreak() -> {
                flush()
                append("<hr>")
            }
            line.startsWith('#') && line.takeWhile { it == '#' }.length in 1..6 && line.dropWhile { it == '#' }.startsWith(' ') -> {
                flush()
                val level = line.indexOf(' ')
                append("<h$level>${spans(line.drop(level + 1))}</h$level>")
            }
            quotePrefix.containsMatchIn(line) -> {
                flush()
                val content = mutableListOf(line.replaceFirst(quotePrefix, ""))
                while (i < lines.size) {
                    val next = lines[i]
                    if (next.isNotBlank() && !quotePrefix.containsMatchIn(next)) break
                    content.add(next.replaceFirst(quotePrefix, ""))
                    i++
                }
                quote(content)
            }
            listItem.containsMatchIn(line) -> {
                flush()
                i = markdownList(lines, i - 1, spans)
            }
            else -> {
                val next = markdownTable(lines, i - 1, spans, ::flush)
                if (next != null) i = next else {
                    paragraph.add(line)
                    if (depth == 0) flush()
                }
            }
        }
    }
    flush()
}
