package chat.rill.core

enum class MentionKind { Person, Group, Topic, Channel }

data class Mention(val name: String, val kind: MentionKind, val id: Long? = null) {
    fun markdown(silent: Boolean = false): String {
        val prefix = if (silent) "@_" else "@"
        return when (kind) {
            MentionKind.Person -> "$prefix**$name|$id**"
            MentionKind.Group -> "$prefix*$name*"
            MentionKind.Topic, MentionKind.Channel -> "$prefix**$name**"
        }
    }
}

fun Person.mention() = Mention(name, MentionKind.Person, id)

data class MentionQuery(val range: Selection, val query: String, val silent: Boolean) {
    fun complete(mention: Mention): Selection {
        val suffix = range.text.getOrNull(range.end)
        return range.insert(mention.markdown(silent) + if (suffix == null || suffix.isLetterOrDigit()) " " else "")
    }

    fun toggle() = range.insert((if (silent) "@" else "@_") + query)

    fun matches(directory: GroupDirectory, me: Long, muted: Set<Long>, channel: Boolean): List<Mention> = buildList {
        fun matches(name: String) = name.contains(query, ignoreCase = true)
        if (channel && !silent && query.isNotBlank()) {
            if ("topic".startsWith(query, true)) add(Mention("topic", MentionKind.Topic))
            if (listOf("all", "everyone", "channel", "stream").any { it.startsWith(query, true) }) add(Mention("all", MentionKind.Channel))
        }
        for (person in directory.people) {
            if (person.id !in muted && matches(person.name)) add(person.mention())
        }
        for (group in directory.groups.values) {
            if (group.system || group.inactive || !matches(group.name)) continue
            if (group.mentionPermission?.let { directory.allows(it, me) } != false) add(Mention(group.name, MentionKind.Group, group.id))
        }
    }.sortedBy { !it.name.startsWith(query, true) }
}

/** Complete only the token immediately before a collapsed cursor, never an address or an existing mention. */
fun Selection.mentionQuery(): MentionQuery? {
    if (start != end || start == 0) return null
    val at = text.lastIndexOf('@', start - 1)
    if (at < 0 || start - at > 128 || (at > 0 && !text[at - 1].isWhitespace() && text[at - 1] !in "([{'\"")) return null
    val token = text.substring(at + 1, start)
    val silent = token.startsWith('_')
    val query = token.removePrefix("_")
    if (query.startsWith(' ') || query.any { it.isISOControl() || it in "*`|<>:;!?" }) return null
    return MentionQuery(Selection(text, at, start), query, silent)
}
