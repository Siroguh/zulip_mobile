package chat.zurill.core

import java.time.LocalDate
import java.time.ZoneId

data class Term(val operator: String, val operand: String, val negated: Boolean = false)

internal fun String.searchOperator() = when (this) {
    "pm-with", "dm-with" -> "dm"
    "stream" -> "channel"
    "streams" -> "channels"
    else -> this
}

enum class SearchFilter(val syntax: String, val since: Int = 0) {
    Public("channels:public"), WebPublic("channels:web-public"), Archived("channels:archived", 489),
    Unread("is:unread"), Starred("is:starred"), Mentioned("is:mentioned"), Alerted("is:alerted"),
    Direct("is:dm"), Resolved("is:resolved"), Followed("is:followed", 265), Muted("is:muted", 366),
    Link("has:link"), Attachment("has:attachment"), Image("has:image"), Reaction("has:reaction", 249),
    Home("in:home"), All("in:all");

    val operand = syntax.substringAfter(':')
    companion object {
        private val groups = entries.groupBy { it.syntax.substringBefore(':') }
        fun choices(operator: String) = groups[operator]
    }
}

private fun Term.requiredLevel() = when (operator) {
    "dm-including" -> 177 // group-pm-with excludes one-to-one messages.
    "topic" -> if (operand.isEmpty()) 334 else 0
    else -> SearchFilter.choices(operator)?.find { it.operand == operand }?.since ?: 0
}

internal val searchToken = Regex("""(?:[^\s"]++|"[^"]*"?)+""")

// Keep readable quoted phrases, using Zulip's percent escapes for literal quotes and percent signs.
internal fun String.searchOperand(): String {
    val escaped = replace("%", "%25").replace("\"", "%22").replace("+", "%2B")
    return if (isEmpty() || any(Char::isWhitespace)) "\"$escaped\"" else escaped
}

internal fun String.decodeSearchOperand(): String {
    val raw = removeSurrounding("\"")
    return if ('%' !in raw) raw else runCatching { java.net.URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
}

enum class SearchIssue {
    InvalidId, InvalidDate, MultipleAnchors, UnsupportedDate, ConflictingScope, MultipleWith, UnsupportedWith,
    ChoosePerson, MissingOperand, UnsupportedMentions, UnknownOperand, UnsupportedFilter, MixedDestinations,
}

/** One occurrence in the editable text, before expanding DM lists or adding the conversation scope. */
class SearchClause internal constructor(val term: Term, internal val range: IntRange)

/** Preserve quoted phrases and unknown prefixes (notably https:) as search text. Keep the
 * conversation structural: its topic may contain quotes or look like a filter itself. */
data class Search(val text: String, val scope: Conversation? = null) {
    val filters: List<SearchClause>
    private val input: List<Term>
    init {
        val clauses = mutableListOf<SearchClause>()
        val words = mutableListOf<String>()
        for (match in searchToken.findAll(text)) {
            val word = match.value
            val prefix = word.removePrefix("-").substringBefore(':')
            val operator = prefix.searchOperator()
            val value = word.substringAfter(':', "")
            if (operator in operators && ':' in word) {
                val operand = when (operator) {
                    "topic", "channel" -> value.decodeSearchOperand()
                    "is" -> value.removeSurrounding("\"").let { if (it == "private") "dm" else it }
                    else -> value.removeSurrounding("\"")
                }
                clauses.add(SearchClause(Term(operator, operand, word.startsWith('-')), match.range))
            } else words += word
        }
        filters = clauses
        input = buildList {
            clauses.mapTo(this) { it.term }
            if (words.isNotEmpty()) add(Term("search", words.joinToString(" ")))
        }
    }

    /** Splice just this occurrence. Rebuilding from the narrow would lose anchors, spelling,
     * quoting, keyword order and the distinction between a group and separate exclusions. */
    fun editFilter(previous: SearchClause?, replacement: Term?): Search {
        require(previous == null || previous in filters)
        if (replacement == null) {
            val range = requireNotNull(previous).range
            val after = range.last + 1
            val next = when {
                after < text.length -> text.removeRange(range.first, after + 1)
                range.first > 0 -> text.removeRange(range.first - 1, after)
                else -> ""
            }
            return copy(text = next)
        }
        if (previous?.term == replacement || previous == null && filters.any { it.term == replacement }) return this
        val body = when {
            previous != null && previous.term.copy(negated = replacement.negated) == replacement ->
                text.substring(previous.range).removePrefix("-")
            replacement.operator == "channel" || replacement.operator == "topic" ->
                "${replacement.operator}:${replacement.operand.searchOperand()}"
            replacement.operand.any(Char::isWhitespace) -> "${replacement.operator}:\"${replacement.operand}\""
            else -> "${replacement.operator}:${replacement.operand}"
        }
        val token = if (replacement.negated) "-$body" else body
        val target = previous ?: if (replacement.operator in positions) filters.singleOrNull { it.term.operator in positions } else null
        return copy(text = when {
            target != null -> text.replaceRange(target.range, token)
            // An unfinished quote at the end would absorb an appended filter.
            text.count { it == '"' } % 2 != 0 -> "$token $text"
            text.isEmpty() || text.last().isWhitespace() -> text + token
            else -> "$text $token"
        })
    }

    /** Like an inline suggestion, leave a separator before the next keyword. */
    fun resumeTyping(): String = if (filters.lastOrNull()?.range?.last == text.lastIndex) "$text " else text

    fun filterOperators(level: Int, excluded: Boolean) = buildList {
        if (!excluded && level >= 445) add("date")
        if (scope == null) {
            add("channel")
            add("topic")
        }
        add("sender")
        add("has")
        add("is")
        if (level >= 446) add("mentions")
        if (scope == null) {
            add("dm")
            if (level >= 177) add("dm-including")
            add("channels")
        }
        add("in")
        if (!excluded) {
            add("id")
            if (scope == null && level >= 271) add("with")
            add("near")
        }
    }

    // near and date position a window; neither is a server-side filter.
    private val anchors = input.filter { it.operator in positions }
    val anchored get() = anchors.isNotEmpty()
    val hasFilters = input.any { it.operator != "search" }
    val followsMessage = input.any { it.operator == "with" }
    // The target may have moved between showing the results and submitting a bulk update.
    val canMarkRange get() = !anchored && !followsMessage
    // Keep grouped people in the web fragment. Zulip expects a separate dm-including
    // term per participant on the wire, for both search and bulk flag changes.
    internal val fragmentTerms = buildList {
        when (scope) {
            is Conversation.Thread -> {
                add(Term("channel", scope.channel.id.toString()))
                add(Term("topic", scope.topic))
            }
            is Conversation.Direct -> add(Term("dm", scope.people.joinToString(",") { it.id.toString() }))
            null -> Unit
        }
        addAll(input)
    }
    val terms = if (!anchored && fragmentTerms.none { it.operator == "dm-including" && ',' in it.operand }) fragmentTerms else buildList {
        for (term in fragmentTerms) when (term.operator) {
            in positions -> Unit
            "dm-including" -> term.operand.split(',').forEach { add(term.copy(operand = it)) }
            else -> add(term)
        }
    }

    fun issue(level: Int): SearchIssue? = when {
        scope != null && input.any { it.operator in scopeOperators } -> SearchIssue.ConflictingScope
        anchors.size > 1 -> SearchIssue.MultipleAnchors
        input.count { it.operator == "with" } > 1 -> SearchIssue.MultipleWith
        input.any { it.operator == "id" && !it.operand.validId() || (it.operator == "near" || it.operator == "with") &&
            (it.negated || !it.operand.validId()) } -> SearchIssue.InvalidId
        followsMessage && level < 271 -> SearchIssue.UnsupportedWith
        input.any { it.operator == "mentions" } && level < 446 -> SearchIssue.UnsupportedMentions
        input.any { it.operator in peopleOperators && !it.validPeople() } -> SearchIssue.ChoosePerson
        input.any { it.operand.isEmpty() && it.operator != "topic" && it.operator != "date" } -> SearchIssue.MissingOperand
        terms.any { term -> SearchFilter.choices(term.operator)?.none { it.operand == term.operand } == true } -> SearchIssue.UnknownOperand
        // The server ignores negation on in:all; never turn that into an organization-wide bulk change.
        Term("in", "all", negated = true) in terms -> SearchIssue.UnknownOperand
        terms.any { it.requiredLevel() > level } -> SearchIssue.UnsupportedFilter
        !followsMessage && terms.any { !it.negated && (it.operator == "dm" || it.operator == "dm-including" || it == Term("is", "dm")) } &&
            terms.any { !it.negated && it.operator in channelOperators || it == Term("is", "dm", true) } -> SearchIssue.MixedDestinations
        anchors.any { it.operator == "date" && (it.negated || it.operand.date() == null) } -> SearchIssue.InvalidDate
        anchors.any { it.operator == "date" } && level < 445 -> SearchIssue.UnsupportedDate
        else -> null
    }

    fun initialPosition(zone: ZoneId = ZoneId.systemDefault()): Position? {
        val anchor = anchors.singleOrNull() ?: return null
        return if (anchor.operator == "near") anchor.operand.toLongOrNull()?.let { Position.Around(it) }
        else anchor.operand.date()?.atStartOfDay(zone)?.toEpochSecond()?.let { Position.Date(it) }
    }

    private fun String.validId() = (toLongOrNull() ?: 0) > 0 && all { it in '0'..'9' }
    private fun Term.validPeople(): Boolean {
        val values = if (operator == "dm" || operator == "dm-including") operand.split(',') else listOf(operand)
        if (operator == "dm-including" && values.size > 1 && values.distinct().size != values.size) return false
        return values.all { it == "me" || it.validId() } || values.all { '@' in it }
    }
    private fun String.date() = if (length == 10) runCatching { LocalDate.parse(this) }.getOrNull()?.takeIf { it.year > 0 } else null

    private companion object {
        val positions = setOf("near", "date")
        val peopleOperators = setOf("sender", "mentions", "dm-including", "dm")
        val channelOperators = setOf("channel", "channels", "topic")
        val scopeOperators = channelOperators + setOf("dm", "with")
        val operators = setOf("is", "has", "in", "id") + peopleOperators + scopeOperators + positions
    }
}
