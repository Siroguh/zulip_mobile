package chat.zurill.core

enum class MentionKind { Person, Group, Topic, Channel }

/** Search hints belong to the current directory, never to a message or saved recipient. */
class MentionPeople(val people: List<Person>, val aliases: Map<Long, List<String>> = emptyMap())

data class Mention(val name: String, val kind: MentionKind, val id: Long? = null, val matchedAlias: String? = null) {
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

    fun matches(directory: GroupDirectory, me: Long, muted: Set<Long>, channel: Boolean,
                aliases: Map<Long, List<String>> = emptyMap()): List<Mention> = buildList {
        fun matches(name: String) = name.contains(query, ignoreCase = true)
        if (channel && !silent && query.isNotBlank()) {
            if ("topic".startsWith(query, true)) add(Mention("topic", MentionKind.Topic))
            if (listOf("all", "everyone", "channel", "stream").any { it.startsWith(query, true) }) add(Mention("all", MentionKind.Channel))
        }
        for (person in directory.people) {
            if (person.id in muted) continue
            if (matches(person.name) || person.id.toString() == query) add(person.mention())
            else aliases[person.id]?.firstOrNull { it.startsWith(query, true) }?.let {
                add(person.mention().copy(matchedAlias = it))
            }
        }
        for (group in directory.groups.values) {
            if (group.system || group.inactive || !matches(group.name)) continue
            if (group.mentionPermission?.let { directory.allows(it, me) } != false) add(Mention(group.name, MentionKind.Group, group.id))
        }
    }.sortedBy { !it.name.startsWith(query, true) }
}

/** An email lookup needs an explicit leading @. Leave ordinary addresses and completed Markdown alone. */
fun Selection.mentionQuery(): MentionQuery? {
    if (start != end || start == 0) return null
    var at = text.lastIndexOf('@', start - 1)
    fun boundary() = at == 0 || at > 0 && (text[at - 1].isWhitespace() || text[at - 1] in "([{'\"")
    if (!boundary()) {
        // The last @ can be the separator in @local@domain, not a second trigger.
        val separator = at
        if (separator <= 0 || start - separator > 128) return null
        at = text.lastIndexOf('@', separator - 1)
        if (!boundary() || start - at > 128 || separator <= at + 1 ||
            (at + 1 until start).any { text[it].isWhitespace() }) return null
    }
    if (start - at > 128 || text.inCode(at)) return null
    val token = text.substring(at + 1, start)
    val silent = token.startsWith('_')
    val query = token.removePrefix("_")
    if (query.startsWith(' ') || query.startsWith('@') || query.any { it.isISOControl() || it in "*`|<>:;!?" }) return null
    return MentionQuery(Selection(text, at, start), query, silent)
}
