package chat.zurill.core

data class EmojiQuery(val range: Selection, val query: String) {
    fun complete(choice: EmojiChoice): Selection {
        val suffix = range.text.getOrNull(range.end)
        return range.insert(choice.text + if (suffix == null || suffix.isLetterOrDigit()) " " else "")
    }
}

/** Recognize an unfinished :name at a word boundary. Leave URLs, clock times and code alone. */
fun Selection.emojiQuery(): EmojiQuery? {
    if (start != end || start < 2) return null
    val colon = text.lastIndexOf(':', start - 1)
    if (colon < 0 || start - colon !in 2..101) return null
    val before = text.getOrNull(colon - 1)
    if (before != null && !before.isWhitespace() && before !in "([{'\"") return null
    val token = text.substring(colon + 1, start)
    // Leave common emoticons alone. A longer name like :Party still completes normally.
    if (token.length == 1 && token[0] in "DOP") return null
    if (token.any { !it.isLetterOrDigit() && it !in "+_-" } || text.inCode(colon)) return null
    var right = start
    while (right < text.length && (text[right].isLetterOrDigit() || text[right] in "+_-")) right++
    if (text.getOrNull(right) == ':') right++
    return EmojiQuery(Selection(text, colon, right), token)
}
