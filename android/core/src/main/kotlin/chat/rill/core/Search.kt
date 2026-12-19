package chat.rill.core

import java.time.LocalDate
import java.time.ZoneId

data class Term(val operator: String, val operand: String, val negated: Boolean = false)

enum class SearchIssue { InvalidId, InvalidDate, MultipleAnchors, UnsupportedDate, ConflictingScope, MultipleWith, UnsupportedWith }

/** Preserve quoted phrases and unknown prefixes (notably https:) as search text. Keep the
 * conversation structural: its topic may contain quotes or look like a filter itself. */
data class Search(val text: String, val scope: Conversation? = null) {
    private val input = buildList {
        val words = mutableListOf<String>()
        for (match in token.findAll(text)) {
            val word = match.value
            val prefix = word.removePrefix("-").substringBefore(':')
            val operator = if (prefix == "dm-with") "dm" else prefix
            val value = word.substringAfter(':', "")
            if (operator in operators && (value.isNotEmpty() || ':' in word && operator in positioned)) {
                add(Term(operator, value.removeSurrounding("\""), word.startsWith('-')))
            } else words += word
        }
        if (words.isNotEmpty()) add(Term("search", words.joinToString(" ")))
    }

    // near and date position a window; neither is a server-side filter.
    private val anchors = input.filter { it.operator in positions }
    val anchored get() = anchors.isNotEmpty()
    val followsMessage = input.any { it.operator == "with" }
    // The target may have moved between showing the results and submitting a bulk update.
    val canMarkRange get() = !anchored && !followsMessage
    val terms = buildList {
        when (scope) {
            is Conversation.Thread -> {
                add(Term("channel", scope.channel.id.toString()))
                add(Term("topic", scope.topic))
            }
            is Conversation.Direct -> add(Term("dm", scope.people.joinToString(",") { it.id.toString() }))
            null -> Unit
        }
        input.filterNotTo(this) { it.operator in positions }
    }

    fun issue(level: Int): SearchIssue? = when {
        scope != null && input.any { it.operator in scopeOperators } -> SearchIssue.ConflictingScope
        anchors.size > 1 -> SearchIssue.MultipleAnchors
        input.count { it.operator == "with" } > 1 -> SearchIssue.MultipleWith
        input.any { it.operator == "id" && !it.operand.validId() || (it.operator == "near" || it.operator == "with") &&
            (it.negated || !it.operand.validId()) } -> SearchIssue.InvalidId
        followsMessage && level < 271 -> SearchIssue.UnsupportedWith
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
    private fun String.date() = if (length == 10) runCatching { LocalDate.parse(this) }.getOrNull()?.takeIf { it.year > 0 } else null

    private companion object {
        val token = Regex("""(?:[^\s"]++|"[^"]*"?)+""")
        val positions = setOf("near", "date")
        val positioned = positions + setOf("id", "with")
        val scopeOperators = setOf("channel", "channels", "topic", "dm", "with")
        val operators = setOf("is", "has", "sender", "mentions", "dm-including", "in") + scopeOperators + positioned
    }
}
