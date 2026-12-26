package chat.zurill.core

private const val messageLimit = 256
private const val reactionsPerMessage = 16
private typealias EmojiKey = Pair<String, String>

/** One workspace's confirmed reactions. Keep only IDs and codes, never messages or emoji names. */
class EmojiFrequency internal constructor(private val me: Long) {
    private val byMessage = linkedMapOf<Long, MutableSet<EmojiKey>>()

    // A by-name request has no verified identity until the event or next history page arrives.
    private fun Reaction.identity(): EmojiKey? {
        if (userId != me || emoji.code.length !in 1..96) return null
        when (emoji.type) {
            "unicode_emoji" -> if (emoji.code.any { it !in '0'..'9' && it !in 'a'..'f' && it != '-' }) return null
            "realm_emoji" -> if (emoji.code.any { it !in '0'..'9' }) return null
            else -> return null
        }
        return emoji.key
    }

    private fun remember(id: Long, keys: MutableSet<EmojiKey>) {
        if (keys.isEmpty()) {
            byMessage.remove(id)
            return
        }
        byMessage[id] = keys
        if (byMessage.size > messageLimit) byMessage.remove(byMessage.keys.first())
    }

    /** A reconciled page replaces each message's votes, including removals while disconnected. */
    internal fun record(messages: List<Message>) {
        for (row in messages) {
            if (row.id <= 0 || row.reactions.isEmpty() && row.id !in byMessage) continue
            val keys = linkedSetOf<EmojiKey>()
            for (reaction in row.reactions) {
                keys.add(reaction.identity() ?: continue)
                if (keys.size == reactionsPerMessage) break
            }
            remember(row.id, keys)
        }
    }

    internal fun receive(updates: List<MessageUpdate>) {
        for (update in updates) when (update) {
            is MessageUpdate.Delete -> update.ids.forEach(::forget)
            is MessageUpdate.New -> if (update.message.id !in byMessage && update.message.reactions.isNotEmpty()) {
                record(listOf(update.message))
            }
            is MessageUpdate.React -> {
                val key = update.reaction.identity() ?: continue
                if (update.id <= 0) continue
                val keys = byMessage[update.id] ?: linkedSetOf()
                if (update.add) {
                    if (keys.size == reactionsPerMessage || !keys.add(key)) continue
                } else if (!keys.remove(key)) continue
                remember(update.id, keys)
            }
            else -> Unit
        }
    }

    internal fun forget(id: Long) { byMessage.remove(id) }
    internal fun clear() = byMessage.clear()

    private class Score(var count: Int = 0, var newest: Long = 0)

    /** Resolve against the active picker catalog so a reused name never inherits an old ID's score. */
    fun choices(index: EmojiIndex): List<EmojiChoice> {
        if (byMessage.isEmpty()) return emptyList()
        val scores = mutableMapOf<EmojiKey, Score>()
        for ((id, keys) in byMessage) for (key in keys) {
            val score = scores.getOrPut(key) { Score() }
            score.count++
            score.newest = maxOf(score.newest, id)
        }
        return index.choices.mapNotNull { item -> scores[item.emoji.key]?.let { item to it } }
            .sortedWith(compareByDescending<Pair<EmojiChoice, Score>> { it.second.count }.thenByDescending { it.second.newest })
            .take(6).map { it.first }
    }
}
