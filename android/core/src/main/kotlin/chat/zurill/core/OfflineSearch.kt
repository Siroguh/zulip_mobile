package chat.zurill.core

/** Messages stay chronological for reading. Indices address the full conversation, including context. */
class OfflineThread internal constructor(val messages: List<OfflineRow>, val matches: List<Int>) {
    val latest get() = messages[matches.last()]
}

/** Group once per snapshot so typing and toggling the filter reuse the same conversation rows. */
class OfflineSearch(copy: OfflineCopy) {
    private val threads = copy.rows.groupBy { it.key }.values

    fun find(query: String, unreadOnly: Boolean, filesOnly: Boolean = false): List<OfflineThread> {
        val term = query.trim()
        return threads.mapNotNull { messages ->
            val matches = messages.indices.filter { index ->
                val row = messages[index]
                (!unreadOnly || row.unread) && (!filesOnly || row.files.any { it.saved != null }) &&
                    (term.isEmpty() || row.sender.contains(term, true) ||
                    row.text.contains(term, true) || row.title.contains(term, true) || row.files.any { it.name.contains(term, true) })
            }
            if (matches.isEmpty()) null else OfflineThread(messages, matches)
        }.sortedByDescending { it.latest.id }
    }
}
