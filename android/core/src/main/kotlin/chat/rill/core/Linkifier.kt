package chat.rill.core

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
        if (pattern.length > 4096) return null
        val regex = try { Pattern.compile(pattern) } catch (_: PatternSyntaxException) { return RuleIssue.Pattern }
        val names = regex.namedGroups()
        for (template in alternatives + url) {
            if (variables(template) != names.keys) return RuleIssue.Urls
        }
        if (example.isEmpty()) return null
        val match = regex.matcher(example)
        if (!match.find()) return RuleIssue.Example
        if (reverse.isEmpty()) return null
        // Literal braces use {{ and }}. Each placeholder must reproduce the example exactly.
        var index = 0
        var offset = 0
        while (index < reverse.length) {
            val c = reverse[index++]
            val value = when {
                (c == '{' || c == '}') && reverse.getOrNull(index) == c -> { index++; c.toString() }
                c == '{' -> {
                    val end = reverse.indexOf('}', index)
                    if (end < 0) return RuleIssue.Reverse
                    val group = names[reverse.substring(index, end)] ?: return RuleIssue.Reverse
                    index = end + 1
                    match.group(group).orEmpty()
                }
                else -> c.toString()
            }
            if (!example.startsWith(value, offset)) return RuleIssue.Reverse
            offset += value.length
        }
        return if (offset == example.length) null else RuleIssue.Reverse
    }

    // Compare the names in RFC 6570 expressions, including operators, lists and modifiers.
    private fun variables(template: String): Set<String>? {
        val names = mutableSetOf<String>()
        var index = 0
        while (index < template.length) {
            val c = template[index++]
            if (c == '}' || c.isWhitespace()) return null
            if (c != '{') continue
            val end = template.indexOf('}', index)
            if (end <= index) return null
            if (template[index] in "+#./;?&") index++
            for (variable in template.substring(index, end).split(',')) {
                val name = variable.removeSuffix("*").substringBefore(':')
                if (name.isBlank()) return null
                names.add(name)
            }
            index = end + 1
        }
        return names
    }
}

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
