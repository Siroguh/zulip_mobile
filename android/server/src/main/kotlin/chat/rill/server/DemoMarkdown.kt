package chat.rill.server

import java.time.OffsetDateTime

// Small, offline subset for the demo. Real previews and sent messages always use Zulip's renderer.
private fun String.escaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
private val token = Regex("""`([^`]+)`|<time:([^>]+)>|\[([^\]]+)]\(((?:https?://|/user_uploads/)[^\s)]+)\)|\*\*([^*]+)\*\*|\*([^*]+)\*|~~([^~]+)~~""")

private fun inlineDemo(line: String): String = buildString {
    var cursor = 0
    for (match in token.findAll(line)) {
        append(line.substring(cursor, match.range.first).escaped())
        val groups = match.groupValues
        when {
            groups[1].isNotEmpty() -> append("<code>${groups[1].escaped()}</code>")
            groups[2].isNotEmpty() -> {
                val instant = runCatching { OffsetDateTime.parse(groups[2]).toInstant() }.getOrNull()
                if (instant == null) append(match.value.escaped()) else append("<time datetime=\"$instant\">$instant</time>")
            }
            groups[3].isNotEmpty() -> append("<a href=\"${groups[4].escaped()}\">${groups[3].escaped()}</a>")
            groups[5].isNotEmpty() -> append("<strong>${groups[5].escaped()}</strong>")
            groups[6].isNotEmpty() -> append("<em>${groups[6].escaped()}</em>")
            else -> append("<del>${groups[7].escaped()}</del>")
        }
        cursor = match.range.last + 1
    }
    append(line.substring(cursor).escaped())
}

private val numbered = Regex("^\\d+\\. ")
internal fun demoMarkdown(text: String): String = buildString {
    val lines = text.lines()
    var i = 0
    while (i < lines.size) {
        val line = lines[i++]
        val ticks = line.takeWhile { it == '`' }
        when {
            ticks.length >= 3 -> {
                val kind = line.drop(ticks.length).trim()
                val start = i
                while (i < lines.size && lines[i].trimEnd() != ticks) i++
                val content = lines.subList(start, i)
                i++
                when (kind.substringBefore(' ')) {
                    "spoiler" -> {
                        append("<div class=\"spoiler-block\"><div class=\"spoiler-header\"><p>")
                        append(inlineDemo(kind.substringAfter(' ', "")))
                        append("</p></div><div class=\"spoiler-content\" aria-hidden=\"true\"><p>")
                        append(content.joinToString("<br>", transform = ::inlineDemo))
                        append("</p></div></div>")
                    }
                    "quote" -> append("<blockquote><p>${content.joinToString("<br>", transform = ::inlineDemo)}</p></blockquote>")
                    else -> append("<pre><code>${content.joinToString("\n").escaped()}</code></pre>")
                }
            }
            line == "---" -> append("<hr>")
            line.startsWith("> ") -> append("<blockquote><p>${inlineDemo(line.drop(2))}</p></blockquote>")
            line.startsWith("* ") -> append("<ul><li>${inlineDemo(line.drop(2))}</li></ul>")
            numbered.containsMatchIn(line) -> append("<ol start=\"${line.substringBefore('.')}\"><li>${inlineDemo(line.substringAfter(". "))}</li></ol>")
            line.isNotBlank() -> append("<p>${inlineDemo(line)}</p>")
        }
    }
}
