package chat.zurill.core

data class CustomEmoji(val id: String, val name: String, val source: String, val still: String?,
                       val inactive: Boolean, val author: Long?) {
    val emoji get() = Emoji(name, id, "realm_emoji")
    val image get() = (still ?: source).takeIf { isImagePath(it) }

    companion object {
        private val path = Regex("""(?:/user_avatars|https://[a-zA-Z0-9.-]+(?::[0-9]+)?(?:/[a-zA-Z0-9_-]+)*)/[0-9]+/emoji/images/(?:still/)?[a-zA-Z0-9_-]+(?:\.[a-zA-Z0-9_-]+)+""")
        internal fun isImagePath(url: String) = path.matches(url)
    }
}

/** Old and newly uploaded images may share a name. Resolve reactions by ID and rendered images by URL. */
class EmojiCatalog(val items: Map<String, CustomEmoji> = emptyMap()) {
    val active = items.values.filterNot { it.inactive }.sortedBy { it.name }
    internal val deactivated by lazy { items.values.filter { it.inactive }.sortedBy { it.name } }
    val names = active.associateBy { it.name }
    val images = items.values.associateBy { it.source }
    fun find(emoji: Emoji) = if (emoji.type == "realm_emoji") items[emoji.code] else null
}
