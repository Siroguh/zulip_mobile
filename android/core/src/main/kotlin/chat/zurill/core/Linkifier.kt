package chat.zurill.core

import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException

data class Linkifier(val id: Long, val rule: LinkRule)

data class LinkRule(val pattern: String = "", val url: String = "", val example: String = "",
                    val reverse: String = "", val alternatives: List<String> = emptyList()) {
    fun normalized() = LinkRule(pattern.trim(), url.trim(), example.trim(), reverse.trim(), alternatives.map { it.trim() }.filter { it.isNotEmpty() })

    fun supports(level: Int) = level >= 176 && (level >= 471 || example.isEmpty() && reverse.isEmpty()) &&
        (level >= 478 || alternatives.isEmpty())

    /** Run only on an explicit review. Never pass organization expressions to a backtracking regex engine. */
    fun validate(): RuleIssue? {
        if (pattern.isBlank()) return RuleIssue.Pattern
        if (url.isBlank() || url in alternatives || alternatives.distinct().size != alternatives.size) return RuleIssue.Urls
        if (reverse.isNotEmpty() && example.isEmpty()) return RuleIssue.Example
        // Leave unusually large expressions to the server rather than compiling them on the device.
        if (!canCompileLocally()) return null
        val regex = try { Pattern.compile(pattern) } catch (_: PatternSyntaxException) { return RuleIssue.Pattern }
        val names = regex.namedGroups()
        for (template in alternatives + url) {
            if (LinkTemplate.parse(template)?.names != names.keys) return RuleIssue.Urls
        }
        if (example.isEmpty()) return null
        val match = regex.matcher(example)
        if (!match.find()) return RuleIssue.Example
        if (reverse.isEmpty()) return null
        val result = expandReverse(example.length) { name -> names[name]?.let { match.group(it).orEmpty() } }
        return if (result == example) null else RuleIssue.Reverse
    }

    // RE2/J expands counted repetitions at compile time. Bound even nested repetitions.
    internal fun canCompileLocally(): Boolean {
        if (pattern.length !in 1..4096 || pattern.count { it == '(' } > 64) return false
        var budget = 32_768 / pattern.length
        for (repeat in repetitions.findAll(pattern)) {
            val count = repeat.groupValues[2].ifEmpty { repeat.groupValues[1] }.toIntOrNull() ?: return false
            budget /= count.coerceAtLeast(1)
            if (budget == 0) return false
        }
        return true
    }

    // Literal braces use {{ and }}. Keep expansion bounded even for repeated placeholders.
    internal fun expandReverse(limit: Int, capture: (String) -> String?): String? {
        var index = 0
        val result = StringBuilder()
        while (index < reverse.length) {
            val c = reverse[index++]
            val value = when {
                (c == '{' || c == '}') && reverse.getOrNull(index) == c -> { index++; c.toString() }
                c == '{' -> {
                    val end = reverse.indexOf('}', index)
                    if (end < 0) return null
                    val group = capture(reverse.substring(index, end)) ?: return null
                    index = end + 1
                    group
                }
                else -> c.toString()
            }
            if (value.length > limit - result.length) return null
            result.append(value)
        }
        return result.toString()
    }
}

private val repetitions = Regex("""\{([0-9]+)(?:,([0-9]*))?\}""")

enum class RuleIssue { Duplicate, Pattern, Urls, Example, Reverse }

sealed interface LinkifierChange {
    data class Write(val id: Long?, val rule: LinkRule) : LinkifierChange
    data class Remove(val id: Long) : LinkifierChange
    data class Order(val ids: List<Long>) : LinkifierChange
}

interface LinkifierClient {
    suspend fun linkifiers(): List<Linkifier>
    suspend fun changeLinkifiers(change: LinkifierChange, level: Int): Long?
}
