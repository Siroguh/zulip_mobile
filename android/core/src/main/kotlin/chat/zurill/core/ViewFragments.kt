package chat.zurill.core

enum class BuiltInView(val fragment: String) {
    Inbox("inbox"), Recent("recent"), Feed("feed"), Mentions("narrow/is/mentioned"),
    Reactions("narrow/has/reaction/sender/me"), Starred("narrow/is/starred"), Drafts("drafts"),
    Scheduled("scheduled"), Reminders("reminders"),
}

data class NavigationView(val fragment: String, val pinned: Boolean, val name: String? = null) {
    val builtIn get() = BuiltInView.entries.find { it.fragment == fragment }
    val query get() = when (builtIn) {
        BuiltInView.Inbox -> Search("is:unread in:home")
        BuiltInView.Feed -> Search("in:home")
        else -> fragmentSearch(fragment)
    }
    val supported get() = builtIn != null || query != null
    fun available(level: Int) = supported && query?.issue(level) == null &&
        (builtIn != BuiltInView.Reminders || SavedFeatures(level).available(ScheduleKind.Reminders))
}

// Zulip hashes use a dot in place of each percent escape, including for literal dots.
internal fun String.hashComponent() = buildString {
    val hex = "0123456789ABCDEF"
    for (byte in this@hashComponent.encodeToByteArray()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-~_") append(c)
        else append('.').append(hex[n / 16]).append(hex[n % 16])
    }
}

internal fun String.unescape(dotEscapes: Boolean = true): String? {
    val bytes = ByteArray(length)
    var count = 0
    var index = 0
    while (index < length) {
        val c = this[index++]
        if (c == '%' || dotEscapes && c == '.') {
            val hi = getOrNull(index++)?.digitToIntOrNull(16) ?: return null
            val lo = getOrNull(index++)?.digitToIntOrNull(16) ?: return null
            bytes[count++] = (hi * 16 + lo).toByte()
        } else if (c.code in 33..126) bytes[count++] = c.code.toByte() else return null
    }
    return try { bytes.decodeToString(0, count, throwOnInvalidSequence = true).takeUnless { text -> text.any { it.isISOControl() } } }
    catch (_: CharacterCodingException) { null }
}

private fun String.isId() = (toLongOrNull() ?: 0) > 0 && all { it in '0'..'9' }
private val personOperators = setOf("sender", "mentions", "dm-including", "dm")
private fun String.peopleOperand(operator: String) = this == "me" || isId() ||
    ((operator == "dm" || operator == "dm-including") && split(',').all { it.isId() })

fun Search.viewFragment(channels: List<Channel>, sharingAs: Long? = null): String? {
    if (anchored && sharingAs == null || fragmentTerms.isEmpty()) return null
    val parts = mutableListOf("narrow")
    // Keep shared searches distinct from conversation permalinks ending in /with/{id} or /near/{id}.
    val ordered = if (sharingAs != null && (followsMessage || anchored)) fragmentTerms.sortedBy {
        it.operator != "with" && it.operator != "near" && it.operator != "date"
    } else fragmentTerms
    for (term in ordered) {
        val value = term.operand
        val operand = when (term.operator) {
            "channel" -> if (value.isId()) value else channels.singleOrNull { it.name.equals(value, true) }?.id?.toString() ?: return null
            "dm" -> {
                if (!value.peopleOperand("dm")) return null
                if (sharingAs == null) value else {
                    // A shared DM filter must include the author as well as the other participants.
                    val people = value.split(',').map { if (it == "me") sharingAs else it.toLong() }
                    val ids = people.toSortedSet()
                    if (ids.size != people.size) return null
                    ids.add(sharingAs)
                    ids.joinToString(",") + if (ids.size >= 3) "-group" else "-dm"
                }
            }
            "dm-including" -> {
                if (!value.peopleOperand(term.operator)) return null
                if (',' in value) "$value-group" else value
            }
            in personOperators -> value.takeIf { it.peopleOperand(term.operator) } ?: return null
            else -> value.hashComponent()
        }
        parts += (if (term.negated) "-" else "") + term.operator
        parts += operand
    }
    return parts.joinToString("/").takeIf { fragmentSearch(it) != null }
}

/** Only open a web view if the native search will apply every term without reinterpretation. */
internal fun fragmentSearch(fragment: String): Search? {
    val parts = fragment.split('/')
    if (parts.first() != "narrow" || parts.size < 3 || parts.size % 2 == 0) return null
    val terms = mutableListOf<Term>()
    for (i in 1 until parts.size step 2) {
        val negated = parts[i].startsWith('-')
        val operator = parts[i].removePrefix("-").searchOperator()
        val raw = parts[i + 1].unescape() ?: return null
        val operand = when (operator) {
            "channel" -> raw.substringBefore('-').takeIf { it.isId() } ?: return null
            "is" -> if (raw == "private") "dm" else raw
            in personOperators -> raw.substringBefore('-').takeIf { it.peopleOperand(operator) } ?: return null
            else -> raw
        }
        if (operand.isEmpty() && operator != "topic") return null
        terms += Term(operator, operand, negated)
    }
    // The web client can put keywords before other filters. Native search gathers
    // them at the end; compare the complete input there, including position terms.
    val ordered = if (terms.dropLast(1).any { it.operator == "search" }) terms.sortedBy { it.operator == "search" } else terms
    val text = ordered.joinToString(" ") { term ->
        val value = term.operand
        if (term.operator == "search") value else {
            val operand = when {
                term.operator == "channel" || term.operator == "topic" -> value.searchOperand()
                value.isEmpty() || value.any { it.isWhitespace() } -> "\"$value\""
                else -> value
            }
            (if (term.negated) "-" else "") + term.operator + ":" + operand
        }
    }
    return Search(text).takeIf { it.fragmentTerms == ordered && it.issue(Int.MAX_VALUE) == null }
}
