package chat.zurill.core

import com.google.re2j.Matcher
import com.google.re2j.Pattern
import com.google.re2j.PatternSyntaxException
import java.util.TreeMap

data class LinkShortcut(val range: Selection, val replacement: String) {
    fun apply() = range.insert(replacement)
}

data class LinkMatch(val start: Int, val end: Int, val url: String)

/** Local matching for the composer and demo. Live message bodies always use server HTML. */
class LinkShortcuts(items: List<Linkifier>) {
    private val rules = items.map { item -> lazy { compile(item.rule) } }

    private class Compiled(val rule: LinkRule, val pattern: Pattern, val url: LinkTemplate, val alternatives: List<LinkTemplate>) {
        fun captures(match: Matcher) = pattern.namedGroups().mapValues { match.group(it.value) }
    }

    private fun compile(rule: LinkRule): Compiled? {
        if (!rule.canCompileLocally() || rule.url.length > LinkTemplate.MAX_URL) return null
        // Match Zulip's text boundaries without lookaround, which RE2 does not support.
        val pattern = try {
            Pattern.compile("""(^|\s|\x{0085}|\pZ|['"(,:<])(${rule.pattern})($|[^\pL\pN])""")
        } catch (_: PatternSyntaxException) { return null }
        val url = LinkTemplate.parse(rule.url) ?: return null
        if (url.names != pattern.namedGroups().keys) return null
        val alternatives = rule.alternatives.mapNotNull {
            if (it.length <= LinkTemplate.MAX_URL) LinkTemplate.parse(it)?.takeIf { template -> template.names == url.names } else null
        }
        return Compiled(rule, pattern, url, alternatives)
    }

    /** Offer a substitution only for a whole, plain URL. Never take a URL out of Markdown or code. */
    fun suggest(selection: Selection): LinkShortcut? {
        val text = selection.text
        if (!text.contains("://")) return null
        val start = text.indexOfLastSpaceBefore(selection.start) + 1
        val end = text.indexOfAnySpaceAfter(selection.end)
        if (start == end || end - start > LinkTemplate.MAX_URL) return null
        if (selection.start != selection.end && (selection.start != start || selection.end != end)) return null
        val url = text.substring(start, end)
        if (!url.webUrl() || url.any(Char::isWhitespace) || text.inCode(start) || text.insideLink(start)) return null
        val replacement = reverse(url) ?: return null
        return LinkShortcut(Selection(text, start, end), replacement)
    }

    /** Automatic replacement is limited to inert references. Commands, mentions and Markdown
     * must never be introduced by an organization's reverse template while pasting. */
    internal fun automatic(url: String): String? {
        if ("#narrow/" in url || "#topics/" in url) return null
        val replacement = reverse(url) ?: return null
        return replacement.takeIf { it.first() != '/' && it.all { c -> c.isLetterOrDigit() || c in "#_-./" } &&
            it.any(Char::isLetterOrDigit) && "__" !in it && !it.endsWith('.') }
    }

    private fun reverse(url: String): String? {
        for (entry in rules) {
            val compiled = entry.value ?: continue
            val rule = compiled.rule
            if (rule.reverse.isBlank()) continue
            for (template in listOf(compiled.url) + compiled.alternatives) {
                val values = template.extract(url) ?: continue
                val replacement = rule.expandReverse(512) { name -> if (name in template.names) values[name].orEmpty() else null } ?: continue
                if (replacement.isBlank() || replacement == url || replacement.any { it.isISOControl() }) continue
                val match = compiled.pattern.matcher(replacement)
                if (!match.matches() || match.group(2) != replacement) continue
                val captures = compiled.captures(match)
                if (template.expand(captures) != url) continue
                // A higher-priority pattern could take the same shorthand to a different destination.
                val first = rules.firstOrNull { it.value?.pattern?.matcher(replacement)?.find() == true }
                if (entry !== first || compiled.url.expand(captures)?.webUrl() != true) continue
                return replacement
            }
        }
        return null
    }

    fun links(text: String): List<LinkMatch> {
        if (text.isEmpty()) return emptyList()
        val matches = TreeMap<Int, LinkMatch>()
        for (entry in rules) {
            val compiled = entry.value ?: continue
            val match = compiled.pattern.matcher(text)
            var cursor = 0
            while (cursor < text.length && match.find(cursor)) {
                val start = match.start(2)
                val end = match.end(2)
                // The trailing boundary may also be the next link's leading boundary.
                cursor = maxOf(end, start + 1)
                if (end <= start || (matches.floorEntry(start)?.value?.end ?: 0) > start || (matches.ceilingKey(start) ?: text.length) < end) continue
                val url = compiled.url.expand(compiled.captures(match)) ?: continue
                if (url.webUrl()) matches[start] = LinkMatch(start, end, url)
            }
        }
        return matches.values.toList()
    }
}

internal fun String.webUrl() = startsWith("https://", true) || startsWith("http://", true)

private fun String.indexOfLastSpaceBefore(offset: Int): Int {
    var i = offset - 1
    while (i >= 0 && !this[i].isWhitespace()) i--
    return i
}

private fun String.indexOfAnySpaceAfter(offset: Int): Int {
    var i = offset
    while (i < length && !this[i].isWhitespace()) i++
    return i
}
