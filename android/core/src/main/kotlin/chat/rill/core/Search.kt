package chat.rill.core

data class Term(val operator: String, val operand: String, val negated: Boolean = false)

/** Preserve quoted keyword phrases and unknown prefixes (notably https:) as search text. */
data class Search(val text: String) {
    val terms: List<Term> = buildList {
        val words = mutableListOf<String>()
        for (match in token.findAll(text)) {
            val word = match.value
            val prefix = word.removePrefix("-").substringBefore(':')
            val operator = if (prefix == "dm-with") "dm" else prefix
            val value = word.substringAfter(':', "")
            if (operator in operators && value.isNotEmpty()) {
                add(Term(operator, value.removeSurrounding("\""), word.startsWith('-')))
            } else words += word
        }
        if (words.isNotEmpty()) add(Term("search", words.joinToString(" ")))
    }

    private companion object {
        val token = Regex("""(?:[^\s"]++|"[^"]*"?)+""")
        val operators = setOf("is", "has", "channel", "channels", "topic", "sender", "mentions", "dm", "dm-including", "in")
    }
}
