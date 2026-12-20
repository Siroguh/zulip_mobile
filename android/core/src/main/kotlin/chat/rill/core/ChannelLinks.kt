package chat.rill.core

/** A null channel means we are still completing the channel name. */
data class ChannelQuery(val range: Selection, val channel: Channel?, val query: String) {
    fun topics(channel: Channel) = range.insert("#${channel.name}>")

    fun complete(channel: Channel, topic: Topic? = null, level: Int): Selection {
        val suffix = range.text.getOrNull(range.end)
        val space = if (suffix == null || suffix.isLetterOrDigit()) " " else ""
        return range.insert(channel.markdownLink(topic, level) + space)
    }

    fun channels(items: List<Channel>): List<Channel> = items.filter { it.name.contains(query, true) }
        .sortedBy { !it.name.startsWith(query, true) }.take(50)

    fun topics(items: List<Topic>, empty: String, order: Setting.TopicOrder, level: Int): List<Topic> {
        val words = query.trim().split(Regex("\\s+"))
        return items.filter { row ->
            val label = row.name.ifEmpty { empty }
            (row.name.isNotEmpty() || level >= 346) && words.all { label.contains(it, true) }
        }.orderedBy(order).take(50)
    }
}

private val messageSuffix = Regex("@[0-9]+$")

private fun String.safeLinkName() = none { it in "*>`\\&[]" || it.isISOControl() } && "$$" !in this && trim() == this

/** A topic ending in @123 would otherwise turn into a link to a different message. */
internal fun Channel.shortLink(topic: String?, message: Long?, level: Int): String? {
    if (!name.safeLinkName()) return null
    if (topic == null) return "#**$name**"
    if (!topic.safeLinkName() || messageSuffix.containsMatchIn(topic) || topic.isEmpty() && level < 346) return null
    if (message != null && level < 319) return null
    return "#**$name>$topic${message?.let { "@$it" }.orEmpty()}**"
}

private fun Channel.markdownLink(topic: Topic?, level: Int): String {
    val value = topic?.name
    shortLink(value, null, level)?.let { return it }
    val anchor = topic?.lastMessageId?.takeIf { it > 0 && level >= 271 }
    val href = fragment() + if (value == null) "" else "/topic/${value.hashComponent()}" + (anchor?.let { "/with/$it" } ?: "")
    val label = (if (value == null) "#$name" else "#$name > $value").filterNot { it in "[]\\*`" || it.isISOControl() }
    return "[$label]($href)"
}

/** Recognize an unfinished link at the cursor. An existing channel link can be extended with >. */
fun Selection.channelQuery(channels: List<Channel>, current: Channel?): ChannelQuery? {
    if (start != end || start == 0) return null
    val hash = text.lastIndexOf('#', start - 1)
    if (hash < 0 || start - hash > 256) return null
    val before = text.getOrNull(hash - 1)
    if (before != null && !before.isWhitespace() && before !in "'\"({<") return null
    if (before == '/' && hash > 1 && !text[hash - 2].isWhitespace()) return null
    val token = text.substring(hash + 1, start)
    if (token.startsWith(' ') || token.any { it.isISOControl() || it == '`' } || text.inCode(hash)) return null
    val range = Selection(text, hash, start)
    val channel = when {
        token.startsWith('>') -> current ?: return null
        '>' in token -> {
            val name = token.substringBefore('>').trimEnd().removeSurrounding("**")
            channels.singleOrNull { it.name.equals(name, true) } ?: return null
        }
        token.any { it in "*@" } -> return null
        (' ' in token || token.firstOrNull()?.isDigit() == true) && channels.none { it.name.contains(token, true) } -> return null
        else -> return ChannelQuery(range, null, token)
    }
    val query = token.substringAfter('>').trimStart()
    if ("**" in query) return null
    return ChannelQuery(range, channel, query)
}

internal fun String.inCode(until: Int) = CodeCursor(this).inside(until)

/** Visit candidate positions from left to right without rescanning the entire draft. */
internal class CodeCursor(private val text: String) {
    private var delimiter = 0
    private var tildeFence = 0
    private var i = 0
    fun inside(until: Int): Boolean {
        while (i < until) {
            if (text[i] == '~' && delimiter == 0 && (i == 0 || text[i - 1] == '\n')) {
                val start = i
                while (i < until && text[i] == '~') i++
                val length = i - start
                if (length >= 3 && tildeFence == 0) tildeFence = length
                else if (length == tildeFence && (i == text.length || text[i] == '\n')) tildeFence = 0
                continue
            }
            if (tildeFence != 0) { i++; continue }
            if (text[i] == '\\') { i += 2; continue }
            if (text[i] != '`') { i++; continue }
            val start = i
            while (i < until && text[i] == '`') i++
            val length = i - start
            if (delimiter == 0) delimiter = length else if (delimiter == length) delimiter = 0
        }
        return delimiter != 0 || tildeFence != 0
    }
}
