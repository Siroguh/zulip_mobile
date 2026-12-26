package chat.zurill.core

import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

/** Before feature level 53 Zulip used a fixed limit. Count what normalize_body retains,
 * without trimming indentation or changing the text stored in a draft. */
const val LEGACY_MESSAGE_LIMIT = 10_000

private inline fun <T> String.normalizedBody(block: (start: Int, end: Int) -> T): T {
    var end = length
    while (end > 0 && (this[end - 1].isWhitespace() || this[end - 1] == '\u0085')) end--
    var start = 0
    while (start < end && this[start] == '\n') start++
    return block(start, end)
}

fun String.messageLength(): Int = normalizedBody { start, end -> codePointCount(start, end) }
internal fun String.messageBody(): String = normalizedBody { start, end -> substring(start, end) }

private const val actionPrefix = "/me "
fun String.hasActionPrefix() = startsWith(actionPrefix, indexOfFirst { it != '\n' }.coerceAtLeast(0))
fun String.isActionMessage() = hasActionPrefix() && messageLength() > actionPrefix.length

enum class Format { Bold, Italic, Strike, InlineCode, Math, Mermaid, Table, Link, Bullets, Numbers, Quote, CodeBlock, Spoiler, Rule }

/** UTF-16 offsets match the editor. Only the resulting text belongs in the conversation draft. */
data class Selection(val text: String, val start: Int, val end: Int = start) {
    init { require(start in 0..end && end <= text.length) }
    private val selected get() = text.substring(start, end)
    override fun toString() = "Selection($start..$end)"

    fun insert(value: String): Selection = Selection(text.replaceRange(start, end, value), start + value.length)

    fun insertSnippet(content: String): Selection = if (content.isBlank()) this else insert(buildString {
        if (text.getOrNull(start - 1)?.isWhitespace() == false && !content.first().isWhitespace()) append(' ')
        append(content)
        if (!content.last().isWhitespace() && text.getOrNull(end)?.isWhitespace() != true) append(' ')
    })

    fun toggleAction(): Selection {
        val offset = text.indexOfFirst { it != '\n' }.coerceAtLeast(0)
        val remove = text.hasActionPrefix()
        fun adjust(position: Int) = when {
            position < offset -> position
            remove -> (position - actionPrefix.length).coerceAtLeast(offset)
            else -> position + actionPrefix.length
        }
        val next = text.replaceRange(offset, offset + if (remove) actionPrefix.length else 0, if (remove) "" else actionPrefix)
        return Selection(next, adjust(start), adjust(end))
    }

    fun insertBlock(markdown: String): Selection {
        val before = if (end > 0 && text[end - 1] != '\n') "\n" else ""
        val after = if (text.getOrNull(end) == '\n') "" else "\n"
        return Selection(text, end).insert(before + markdown + after)
    }

    fun time(value: ZonedDateTime) = insert("<time:${value.withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME)}>")

    fun format(style: Format): Selection = when (style) {
        Format.Bold -> wrap("**")
        Format.Italic -> wrap("*")
        Format.Strike -> wrap("~~")
        Format.InlineCode -> unformatCode() ?: if (start == end || '\n' in selected || '`' in selected) fence("") else wrap("`")
        Format.Math -> unformatCode(math = true) ?: if (start == end || '\n' in selected) fence("math") else wrap("\$\$")
        Format.Mermaid -> if (start != end) fence("mermaid") else {
            val template = "flowchart LR\n  A[Start] --> B[End]"
            insert(template).copy(start = start).fence("mermaid")
        }
        Format.Table -> table()
        Format.Link -> {
            val label = selected.replace("[", "\\[").replace("]", "\\]")
            val url = start + label.length + 3
            val edited = insert("[$label](https://)")
            if (label.isEmpty()) edited.copy(start = start + 1, end = start + 1)
            else edited.copy(start = url, end = url + 8)
        }
        Format.Bullets, Format.Numbers -> list(style == Format.Numbers)
        Format.Quote -> fence("quote")
        Format.CodeBlock -> unformatCode() ?: fence("")
        Format.Spoiler -> fence("spoiler")
        Format.Rule -> {
            val prefix = if (start > 0 && text[start - 1] != '\n') "\n" else ""
            Selection(text, end).insert("${if (end == start) prefix else "\n"}---\n")
        }
    }

    private fun table(): Selection {
        val template = start == end
        val rows = if (template) listOf(listOf("Column 1", "Column 2"), listOf("", ""))
            else selected.trimEnd('\r', '\n').lines().map { it.split('\t') }
        val columns = maxOf(2, rows.maxOf { it.size })
        val before = when {
            start == 0 || text.startsWith("\n\n", start - 2) -> ""
            text[start - 1] == '\n' -> "\n"
            else -> "\n\n"
        }
        val after = when {
            text.startsWith("\n\n", end) -> ""
            end == text.length || text[end] == '\n' -> "\n"
            else -> "\n\n"
        }
        val block = buildString {
            fun row(cells: List<String>, width: Int) {
                append("|")
                repeat(width) { i ->
                    val cell = cells.getOrNull(i).orEmpty().replace("\\", "\\\\").replace("|", "\\|")
                    append(" $cell |")
                }
            }
            row(rows.first(), columns)
            append("\n|")
            repeat(columns) { append(" --- |") }
            for (cells in rows.drop(1)) {
                append('\n')
                row(cells, maxOf(2, cells.size))
            }
            if (rows.size == 1) { append('\n'); row(emptyList(), columns) }
        }
        val result = insert(before + block + after)
        val first = start + before.length + 2
        return if (template) result.copy(start = first, end = first + rows.first().first().length) else result
    }

    private fun unformatCode(math: Boolean = false): Selection? {
        if (start == 0 || text[start - 1] != '\n' || text.getOrNull(end) != '\n') return null
        val first = text.lastIndexOf('\n', start - 2) + 1
        val marker = if (math) {
            if (text.inCode(first)) return null
            Regex("(`{3,}|~{3,}) *(?:math|latex)").matchEntire(text.substring(first, start - 1))?.groupValues?.get(1)
        } else Selection(text, start - 1).codeQuery()?.fence
        val closing = "\n${marker ?: return null}"
        if (!text.startsWith(closing, end)) return null
        val after = end + closing.length
        if (after < text.length && text[after] != '\n') return null
        return Selection(text.substring(0, first) + selected + text.substring(after), first, first + selected.length)
    }

    private fun wrap(marker: String): Selection {
        val n = marker.length
        val before = text.substring(0, start)
        val after = text.substring(end)
        if (before.endsWith(marker) && after.startsWith(marker) &&
            !(marker == "*" && before.endsWith("**") && after.startsWith("**") && !before.endsWith("***"))) {
            return Selection(before.dropLast(n) + selected + after.drop(n), start - n, end - n)
        }
        return Selection(before + marker + selected + marker + after, start + n, end + n)
    }

    private fun fence(kind: String): Selection {
        val longest = Regex("`+").findAll(selected).maxOfOrNull { it.value.length } ?: 0
        val ticks = "`".repeat(maxOf(3, longest + 1))
        val opening = "$ticks$kind\n"
        val closing = "\n$ticks"
        val before = text.substring(0, start)
        val after = text.substring(end)
        if (before.endsWith(opening) && after.startsWith(closing)) {
            return Selection(before.dropLast(opening.length) + selected + after.drop(closing.length),
                start - opening.length, end - opening.length)
        }
        val prefix = before + (if (before.isEmpty() || before.endsWith('\n')) "" else "\n") + opening
        val suffix = closing + (if (after.startsWith('\n')) "" else "\n") + after
        return Selection(prefix + selected + suffix, prefix.length, prefix.length + selected.length)
    }

    private fun list(numbered: Boolean): Selection {
        val first = text.lastIndexOf('\n', start - 1) + 1
        val last = if (end > start && text[end - 1] == '\n') end - 1 else text.indexOf('\n', end).let { if (it < 0) text.length else it }
        val lines = text.substring(first, last).lines()
        val marker = if (numbered) Regex("^\\d+\\. ") else Regex("^[-+*] ")
        val remove = lines.all { marker.containsMatchIn(it.trimStart()) }
        val edited = lines.mapIndexed { index, line ->
            val indent = line.takeWhile { it == ' ' || it == '\t' }
            val body = line.drop(indent.length)
            val prefix = if (numbered) "${index + 1}. " else "* "
            indent + if (remove) body.replaceFirst(marker, "") else prefix + body.replaceFirst(Regex("^(?:[-+*]|\\d+\\.) "), "")
        }.joinToString("\n")
        val result = text.replaceRange(first, last, edited)
        if (start == end) return Selection(result, (start + result.length - text.length).coerceIn(first, first + edited.length))
        return Selection(result, first, first + edited.length)
    }
}
