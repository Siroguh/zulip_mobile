package chat.rill.server

import chat.rill.core.UserGroup
import chat.rill.core.CustomEmoji
import chat.rill.core.EmojiIndex
import chat.rill.core.LinkShortcuts
import chat.rill.core.isImage
import chat.rill.core.uploadLink
import java.time.OffsetDateTime

// Small, offline subset for the demo. Real previews and sent messages always use Zulip's renderer.
private fun String.escaped() = replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
private val token = Regex("""`([^`]+)`|<time:([^>]+)>|\[([^\]]+)]\(((?:https?://|/user_uploads/|/?#narrow/)[^\s)]+)\)|\*\*([^*]+)\*\*|\*([^*]+)\*|~~([^~]+)~~|@(_?)(?:\*\*([^*|]+)(?:\|(\d+))?\*\*|\*([^*]+)\*)|(?<![^\s'"({/<])#\*\*([^*>]+)(?:>([^*]*?)(?:@([0-9]+))?)?\*\*""")

private val emojiToken = Regex(""":([\p{L}0-9_+-]+):""")
// Match Zulip's token boundaries. Translate to Unicode before escaping HTML, never into custom shortcodes.
private val emoticonNames = mapOf(":)" to "slight_smile", "(:" to "slight_smile", ":(" to "frown", "<3" to "heart",
    ":|" to "neutral", ":/" to "confused", ";)" to "wink", ":D" to "smile", ":o" to "open_mouth", ":O" to "open_mouth",
    ":p" to "stuck_out_tongue", ":P" to "stuck_out_tongue")
private const val terminal = ",.;?!()\\[\\] \"'\\n\\t"
private val emoticon = Regex("(?<![^$terminal])(?:${emoticonNames.keys.joinToString("|", transform = Regex::escape)})(?![^$terminal])")

private fun inlineDemo(line: String, directory: List<UserGroup>, custom: Map<String, CustomEmoji>, shortcuts: LinkShortcuts,
                       emoticons: Boolean, channelLink: (String, String?) -> String?): String = buildString {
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
            groups[3].isNotEmpty() -> {
                val url = groups[4].escaped()
                val label = groups[3].escaped()
                val file = uploadLink(groups[4], "")
                if (file?.isImage == true) {
                    val thumbnail = "/user_uploads/thumbnail/${url.removePrefix("/user_uploads/")}/840x560.webp"
                    append("<img class=\"inline-image\" alt=\"$label\" data-original-src=\"$url\" src=\"$thumbnail\">")
                } else append("<a href=\"$url\">$label</a>")
            }
            groups[5].isNotEmpty() -> append("<strong>${withEmoji(groups[5])}</strong>")
            groups[6].isNotEmpty() -> append("<em>${withEmoji(groups[6])}</em>")
            groups[7].isNotEmpty() -> append("<del>${withEmoji(groups[7])}</del>")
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
                val id = if (group) directory.find { it.name == name && !it.inactive }?.id else groups[10].toLongOrNull()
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

private val numbered = Regex("^\\d+\\. ")
internal fun demoMarkdown(text: String, groups: List<UserGroup> = emptyList(), custom: Map<String, CustomEmoji> = emptyMap(),
                          shortcuts: LinkShortcuts = LinkShortcuts(emptyList()), emoticons: Boolean = false,
                          channelLink: (String, String?) -> String? = { _, _ -> null }): String = buildString {
    fun inlineDemo(line: String) = inlineDemo(line, groups, custom, shortcuts, emoticons, channelLink)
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
