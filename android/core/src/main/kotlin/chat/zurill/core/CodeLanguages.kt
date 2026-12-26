package chat.zurill.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class CodeLanguage(val name: String, val tag: String)

object CodeLanguages {
    private val catalog by lazy {
        checkNotNull(CodeLanguages::class.java.getResourceAsStream("/pygments.tsv")).bufferedReader().useLines { rows ->
            rows.map { line ->
                val fields = line.split('\t')
                fields.first() to fields.drop(1)
            }.toList()
        }
    }
    private val byTag by lazy { catalog.flatMap { (name, tags) -> tags.map { it to name } }.toMap() }
    private val popular = listOf("python", "javascript", "typescript", "bash", "kotlin", "json", "rust", "sql", "go", "java", "swift", "text")

    fun name(tag: String) = byTag[tag.lowercase()] ?: tag

    private val byName by lazy { catalog.associate { (name, tags) -> name to tags.first() } }
    private val validTag = Regex("[a-zA-Z0-9_+#/-][a-zA-Z0-9_+#./-]{0,39}")
    fun custom(tag: String) = validTag.matches(tag) && tag.lowercase() !in reserved && tag !in byName && tag.lowercase() !in byTag
    fun playable(name: String) = validTag.matches(name) && (name in byName || name == name.lowercase() && custom(name))
    fun knownTag(tag: String) = tag in byTag

    // Zulip preserves custom fences verbatim. Offer Mermaid in the composer without
    // treating it as a Pygments lexer in the organization's language settings.
    suspend fun fences(query: String, playgrounds: List<Playground> = emptyList()): List<CodeLanguage> {
        val choices = search(query, playgrounds)
        if (!"mermaid".startsWith(query, ignoreCase = true)) return choices
        val diagram = CodeLanguage("Mermaid", "mermaid")
        val others = choices.filterNot { it.tag == diagram.tag }
        return if (query.isEmpty()) others + diagram else listOf(diagram) + others
    }

    suspend fun search(query: String, playgrounds: List<Playground> = emptyList()): List<CodeLanguage> = withContext(Dispatchers.Default) {
        val term = query.lowercase()
        val extra = playgrounds.map { it.language }.distinct().filter(::custom)
        if (term.isEmpty()) return@withContext (playgrounds.mapNotNull { byName[it.language] ?: it.language.takeIf(::custom) } + popular)
            .distinct().map { CodeLanguage(name(it), it) }
        (catalog + extra.map { it to listOf(it) }).mapNotNull { (name, tags) ->
            val rank = when {
                tags.any { it.equals(term, true) } -> 0
                name.equals(term, true) -> 1
                name.startsWith(term, true) || tags.first().startsWith(term) -> 2
                tags.any { it.startsWith(term) } -> 3
                name.contains(term, true) || tags.any { term in it } -> 4
                else -> return@mapNotNull null
            }
            val tag = if (rank == 0) tags.first { it.equals(term, true) } else tags.firstOrNull { it.startsWith(term) } ?: tags.first()
            rank to CodeLanguage(name, tag)
        }.sortedBy { it.first }.take(50).map { it.second }
    }
}

private val reserved = setOf("quote", "quoted", "spoiler", "math", "latex")
private val header = Regex("(`{3,}|~{3,}) *([a-zA-Z0-9_+#./-]{0,40})")

class CodeQuery internal constructor(val range: Selection, val query: String, val fence: String) {
    fun complete(choice: CodeLanguage?): Selection {
        val tag = choice?.tag.orEmpty()
        val suffix = when {
            range.end == range.text.length -> "\n\n$fence\n"
            range.text.startsWith("\n$fence", range.end) && range.text.getOrNull(range.end + fence.length + 1) in listOf(null, '\n') -> "\n"
            else -> ""
        }
        val result = range.insert(tag + suffix)
        return Selection(result.text, range.start + tag.length + 1)
    }
}

/** Offer a way to tag a newly formatted block without displacing its body selection. */
fun Selection.untaggedHeader(): Selection? {
    if (start < 4 || text[start - 1] != '\n' || text[start - 2] !in "`~") return null
    val caret = Selection(text, start - 1)
    return caret.takeIf { it.codeQuery()?.query == "" }
}

/** Only complete the opening line. Replace the whole tag even if the caret is in the middle. */
fun Selection.codeQuery(): CodeQuery? {
    if (start != end) return null
    val line = text.lastIndexOf('\n', start - 1) + 1
    if (start - line !in 3..128 || text[line] !in "`~") return null
    val until = text.indexOf('\n', start).let { if (it < 0) text.length else it }
    if (until - line > 128) return null
    val (fence, tag) = header.matchEntire(text.substring(line, until))?.destructured ?: return null
    val from = until - tag.length
    if (start < from || tag.lowercase() in reserved || text.inCode(line)) return null
    return CodeQuery(Selection(text, from, until), text.substring(from, start), fence)
}
