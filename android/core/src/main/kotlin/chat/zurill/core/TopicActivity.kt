package chat.zurill.core

internal fun Set<Change>.affectTopicList() = affectDirectory() || any { it is Change.TopicMoves || it is Change.Retention ||
    it is Change.MessageUpdates && it.items.changesTopics() } ||
    (Change.History in this || Change.NewMessage in this) && none { it is Change.MessageUpdates }

/** A topic's latest message determines both its list position and its displayed spelling. */
internal class TopicActivity {
    private val newest = mutableMapOf<String, Topic>()

    fun record(batch: TopicActivity) {
        for (topic in batch.newest.values) record(topic.name, topic.lastMessageId)
    }

    fun record(name: String, id: Long) {
        val key = name.lowercase()
        if (id > (newest[key]?.lastMessageId ?: 0L)) newest[key] = Topic(name, id)
    }

    fun merge(rows: List<Topic>): List<Topic> {
        if (newest.isEmpty()) return rows
        val incoming = newest.toMutableMap()
        val retained = rows.filter { old ->
            val key = old.name.lowercase()
            val next = incoming[key] ?: return@filter true
            if (next.lastMessageId > old.lastMessageId) return@filter false
            incoming.remove(key)
            true
        }
        if (incoming.isEmpty()) return rows
        // The server returns descending max_id. Usually every arrival goes at the front.
        val additions = incoming.values.sortedByDescending { it.lastMessageId }
        if (retained.isEmpty() || additions.last().lastMessageId > retained.first().lastMessageId) return additions + retained
        return (additions + retained).sortedByDescending { it.lastMessageId }
    }
}
