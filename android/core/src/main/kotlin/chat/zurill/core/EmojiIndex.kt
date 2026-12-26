package chat.zurill.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

enum class EmojiCategory { Custom, Smileys, People, Animals, Food, Travel, Activities, Objects, Symbols, Flags }

/** Use the qualified glyph in the composer, but the unqualified Zulip code for reactions and statuses. */
data class EmojiChoice(val emoji: Emoji, val category: EmojiCategory, val text: String, val aliases: List<String>) {
    private val names = listOf(emoji.name) + aliases

    internal fun rank(term: String, words: List<String>): Int? = when {
        term in names || category != EmojiCategory.Custom && term == text.replace("\uFE0F", "") -> 0
        emoji.name.startsWith(term) -> 1
        aliases.any { it.startsWith(term) } -> 2
        names.any { name -> words.all { it in name } } -> 3
        else -> null
    }
}

class EmojiIndex private constructor(val choices: List<EmojiChoice>) {
    companion object {
        private val whitespace = Regex("\\s+")
        private val unicode by lazy {
            checkNotNull(EmojiIndex::class.java.getResourceAsStream("/zulip-emoji.tsv")).bufferedReader().useLines { rows ->
                rows.map { line ->
                    val fields = line.split('\t')
                    EmojiChoice(Emoji(fields[3], fields[1]), EmojiCategory.valueOf(fields[0]), fields[2], fields.drop(4))
                }.toList()
            }
        }

        private val byName by lazy {
            buildMap {
                for (choice in unicode) {
                    put(choice.emoji.name, choice.text)
                    for (alias in choice.aliases) put(alias, choice.text)
                }
            }
        }

        fun glyph(name: String): String? = byName[name]

        private val display by lazy { EmojiDisplay(unicode) }
        suspend fun display(): EmojiDisplay = withContext(Dispatchers.Default) { display }

        /** Topics are plain Unicode. A custom shortcode there would become part of the topic's name. */
        suspend fun topics(): EmojiIndex = withContext(Dispatchers.Default) { EmojiIndex(unicode) }

        suspend fun load(catalog: EmojiCatalog): EmojiIndex = withContext(Dispatchers.Default) {
            val custom = catalog.active.map { EmojiChoice(it.emoji, EmojiCategory.Custom, it.emoji.label, emptyList()) }
            EmojiIndex(custom + unicode)
        }
    }

    fun search(query: String, category: EmojiCategory? = null): List<EmojiChoice> {
        val term = query.trim().trim(':').lowercase().replace("\uFE0F", "").replace(whitespace, "_")
        val items = if (category == null) choices else choices.filter { it.category == category }
        if (term.isEmpty()) return items
        val words = term.split('_').filter { it.isNotEmpty() }.ifEmpty { listOf(term) }
        return items.mapNotNull { item -> item.rank(term, words)?.let { it to item } }.sortedBy { it.first }.map { it.second }
    }
}
