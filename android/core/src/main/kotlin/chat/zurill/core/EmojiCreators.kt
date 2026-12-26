package chat.zurill.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A selection retains only an ID. A rename keeps the selection; loss of access cannot broaden it. */
sealed interface EmojiCreator {
    data class User(val id: Long) : EmojiCreator
    data object Unknown : EmojiCreator
    data object Unavailable : EmojiCreator
}

data class EmojiUploader(val person: Person, val active: Boolean, val guest: Boolean)

class EmojiCreators internal constructor(
    internal val checked: Map<Long, EmojiUploader?> = emptyMap(),
    val loading: Boolean = false, val problem: Problem? = null,
) {
    internal fun resolved(ids: Set<Long>, users: List<OrganizationUser>): EmojiCreators {
        // A missing or ambiguous directory entry is not an identity, even when its name looks familiar.
        val entries = users.groupBy { it.person.id }
        return EmojiCreators(checked + ids.associateWith { id ->
            entries[id]?.singleOrNull()?.takeIf {
                it.botIdentityKnown && !it.deleted && !it.system && it.person.name.isNotBlank()
            }?.let { EmojiUploader(it.person, it.active, it.role == UserRole.Guest || it.botRole == UserRole.Guest) }
        })
    }

    fun visible(id: Long, muted: Set<Long>?) = if (muted == null || id in muted) null else checked[id]

    fun pending(id: Long?) = loading && id != null && id !in checked

    fun identity(item: CustomEmoji, muted: Set<Long>?): EmojiCreator {
        val id = item.author ?: return EmojiCreator.Unknown
        return if (visible(id, muted) == null) EmojiCreator.Unavailable else EmojiCreator.User(id)
    }

    suspend fun matching(catalog: EmojiCatalog, filter: EmojiFilter, muted: Set<Long>?): List<CustomEmoji> =
        catalog.select(filter.inactive) { source ->
            val term = emojiName(filter.query.trim().trim(':'))
            val creator = filter.creator
            if (term.isEmpty() && creator == null) return@select source
            if (creator is EmojiCreator.User && visible(creator.id, muted) == null) return@select emptyList()
            source.filter { item ->
                val match = when (creator) {
                    null -> true
                    EmojiCreator.Unknown -> item.author == null
                    EmojiCreator.Unavailable -> item.author != null && !pending(item.author) && visible(item.author, muted) == null
                    is EmojiCreator.User -> item.author == creator.id
                }
                match && item.name.contains(term, ignoreCase = true)
            }
        }

    // The creator picker is independent of the emoji-name filter, including when there are no matches.
    suspend fun choices(catalog: EmojiCatalog, inactive: Boolean, muted: Set<Long>?): List<EmojiCreator> =
        catalog.select(inactive) { source ->
            val choices = source.asSequence().filterNot { pending(it.author) }.map { identity(it, muted) }.toSet()
            val people = choices.filterIsInstance<EmojiCreator.User>().sortedWith(
                compareBy<EmojiCreator.User, String>(String.CASE_INSENSITIVE_ORDER) { checked.getValue(it.id)!!.person.name }
                    .thenBy { it.id })
            choices.filterNot { it is EmojiCreator.User } + people
        }

    suspend fun search(choices: List<EmojiCreator>, input: String, muted: Set<Long>?): List<EmojiCreator> {
        val query = input.trim()
        val id = query.removePrefix("#").let { digits -> digits.toLongOrNull()?.takeIf { it.toString() == digits } }
        fun matches() = choices.filter { choice ->
            if (choice is EmojiCreator.User) {
                val user = visible(choice.id, muted) ?: return@filter false
                if (id != null && query.startsWith('#')) choice.id == id
                else query.isEmpty() || choice.id == id || user.person.name.contains(query, ignoreCase = true)
            } else query.isEmpty()
        }
        return if (choices.size < 512) matches() else withContext(Dispatchers.Default) { matches() }
    }
}

private suspend fun <T> EmojiCatalog.select(inactive: Boolean, block: (List<CustomEmoji>) -> T): T {
    fun select() = block(if (inactive) deactivated else active)
    return if (items.size < 512) select() else withContext(Dispatchers.Default) { select() }
}
