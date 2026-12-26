package chat.zurill.core

import kotlinx.coroutines.*

/** Use the original conversation, including an empty topic or a self-DM, as the narrow. */
internal fun Workspace.mediaConversation(): Conversation? {
    val chat = (screen as? Screen.Thread)?.chat ?: return null
    if (!mutesLoaded || chat.key in topicMoves || chat.visibility(policies, subscriptions) == TopicVisibility.Muted ||
        problem == Problem.Forbidden || problem == Problem.Credentials || problem == Problem.MissingChannel) return null
    if (chat.mutedDirect(mutedUsers)) return null
    return chat
}

/** Scoped to one visit. Parse only the incoming page off the UI thread, then reuse
 * unchanged entries across pagination, live arrivals and metadata updates. */
internal class GalleryIndex(private val organization: String) {
    private class Entry(val message: Message, val files: List<GalleryItem>)
    private val rows = mutableMapOf<Long, Entry>()

    private fun entry(message: Message) = Entry(message, message.galleryFiles(organization))

    suspend fun prepare(messages: List<Message>, muted: Set<Long>) {
        if (messages.isEmpty()) return
        val parsed = withContext(Dispatchers.Default) {
            messages.filter { it.sender.id !in muted }.associate { message ->
                ensureActive()
                message.id to entry(message)
            }
        }
        rows.putAll(parsed)
    }

    fun items(visible: List<Message>): List<GalleryItem> {
        val keep = mutableSetOf<Long>()
        val seen = mutableSetOf<String>()
        val result = mutableListOf<GalleryItem>()
        for (message in visible) {
            if (message.id <= 0 || message.match != null || !keep.add(message.id)) continue
            val cached = rows[message.id]
            val row = if (cached != null && cached.message === message) cached else entry(message).also { rows[message.id] = it }
            row.files.filterTo(result) { seen.add(it.file.url) }
        }
        rows.keys.retainAll(keep)
        return result
    }

    fun clear() = rows.clear()
}
