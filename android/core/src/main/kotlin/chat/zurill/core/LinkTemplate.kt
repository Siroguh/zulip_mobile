package chat.zurill.core

import com.google.re2j.Pattern

/** RFC 6570 with scalar values (named RE2 captures). A reverse match is only a
 * candidate: the caller must expand the forward captures and compare the entire URL. */
internal class LinkTemplate private constructor(private val parts: List<Part>) {
    private data class Variable(val name: String, val prefix: Int?)
    private data class Part(val literal: String, val operator: Char, val variables: List<Variable>) {
        val initial get() = if (operator in "#./;?&") operator.toString() else ""
        val separator get() = when (operator) {
            '?', '&' -> "&"
            '.', '/', ';' -> initial
            else -> ","
        }
        val reserved get() = operator == '+' || operator == '#'
        val named get() = operator in "?&;"
    }

    private val fields = parts.flatMap { it.variables }
    val names = fields.map { it.name }.toSet()
    val usesPrefixes get() = fields.any { it.prefix != null }

    fun expand(values: Map<String, String?>): String? {
        val result = StringBuilder()
        for (part in parts) {
            result.append(part.literal)
            var first = true
            for ((name, prefix) in part.variables) {
                val value = values[name] ?: continue
                val length = if (prefix == null || value.codePointCount(0, value.length) <= prefix) value.length
                    else value.offsetByCodePoints(0, prefix)
                result.append(if (first) part.initial else part.separator)
                first = false
                if (part.named) {
                    result.append(name)
                    if (part.operator != ';' || length != 0) result.append('=')
                }
                if (length > MAX_URL) return null
                result.appendEncoded(value.substring(0, length), part.reserved)
                if (result.length > MAX_URL) return null
            }
        }
        return result.toString().takeIf { it.length <= MAX_URL }
    }

    private val matcher by lazy {
        Pattern.compile(buildString {
            for (part in parts) {
                append(Pattern.quote(part.literal))
                for ((index, variable) in part.variables.withIndex()) {
                    val delimiter = if (index == 0) part.initial else part.separator
                    append("(?:").append(Pattern.quote(delimiter))
                    if (part.named) append(Pattern.quote(variable.name)).append(if (part.operator == ';') "=?" else "=")
                    append(if (part.reserved) "(.*?)" else "([a-zA-Z0-9._~%\\-]*?)").append(")?")
                }
            }
        })
    }

    fun extract(url: String): Map<String, String>? {
        if (url.length > MAX_URL || !url.startsWith(parts.first().literal) || fields.size > 64) return null
        val match = matcher.matcher(url)
        if (!match.matches()) return null
        val result = mutableMapOf<String, String>()
        for ((index, field) in fields.withIndex()) {
            val raw = match.group(index + 1) ?: continue
            val value = raw.unescape(dotEscapes = false) ?: return null
            if (result.put(field.name, value)?.let { it != value } == true) return null
        }
        return result
    }

    companion object {
        const val MAX_URL = 8192
        private val spec = Regex("""([a-zA-Z0-9_]+)(?:\*|:([1-9][0-9]{0,3}))?""")

        fun parse(template: String): LinkTemplate? {
            if (template.isEmpty() || template.any { it.isWhitespace() }) return null
            val parts = mutableListOf<Part>()
            var start = 0
            while (start < template.length) {
                val begin = template.indexOf('{', start).takeIf { it >= 0 } ?: template.length
                val literal = template.substring(start, begin)
                if ('}' in literal) return null
                if (begin == template.length) {
                    parts.add(Part(literal, ' ', emptyList()))
                    break
                }
                val end = template.indexOf('}', begin + 1)
                if (end <= begin + 1) return null
                val op = template[begin + 1].takeIf { it in "+#./;?&" }
                val body = template.substring(begin + if (op == null) 1 else 2, end)
                val variables = body.split(',').map {
                    val match = spec.matchEntire(it) ?: return null
                    Variable(match.groupValues[1], match.groupValues[2].toIntOrNull())
                }
                parts.add(Part(literal, op ?: ' ', variables))
                start = end + 1
            }
            return LinkTemplate(parts)
        }
    }
}

private fun StringBuilder.appendEncoded(text: String, reserved: Boolean) {
    val hex = "0123456789ABCDEF"
    val bytes = text.encodeToByteArray()
    for ((i, byte) in bytes.withIndex()) {
        val n = byte.toInt() and 255
        val c = n.toChar()
        val escaped = c == '%' && i + 2 < bytes.size && (1..2).all { bytes[i + it].toInt().toChar().digitToIntOrNull(16) != null }
        if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in "-._~" || reserved && (c in ":/?#[]@!$&'()*+,;=" || escaped)) append(c)
        else append('%').append(hex[n / 16]).append(hex[n % 16])
    }
}
