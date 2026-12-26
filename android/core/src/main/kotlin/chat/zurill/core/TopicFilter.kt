package chat.zurill.core

enum class TopicView { All, Standard, Followed, NotFollowed, Muted }
enum class TopicStatus { Any, Unresolved, Resolved }

private val separators = Regex("[\\s:/_\\-]+")

/** A muted channel still shows its ordinary topics in Standard view. Only explicit mutes count here. */
data class TopicFilter(val view: TopicView = TopicView.All, val status: TopicStatus = TopicStatus.Any, val query: String = "") {
    private val words = query.split(separators).filter(String::isNotEmpty)
    private val literal = query.trim()

    fun matches(topic: Topic, visibility: TopicVisibility, emptyLabel: String): Boolean {
        val included = when (view) {
            TopicView.All -> true
            TopicView.Standard -> visibility != TopicVisibility.Muted
            TopicView.Followed -> visibility == TopicVisibility.Followed
            TopicView.NotFollowed -> visibility != TopicVisibility.Followed
            TopicView.Muted -> visibility == TopicVisibility.Muted
        }
        if (!included || status != TopicStatus.Any && topic.resolved != (status == TopicStatus.Resolved)) return false
        val label = topic.name.ifEmpty { emptyLabel }
        return if (words.isEmpty()) literal.isEmpty() || label.contains(literal, true) else words.all { label.contains(it, true) }
    }
}

/** Keep the activity order within each section. Standard filters explicit topic mutes,
 * while the row style and position also reflect a muted parent channel. */
class TopicList(ordered: List<Topic>, channel: Long, channelMuted: Boolean, policies: Map<String, TopicVisibility>) {
    class Entry(val topic: Topic, internal val explicit: TopicVisibility, val visibility: TopicVisibility)

    private val rows = buildList(ordered.size) {
        val muted = mutableListOf<Entry>()
        val configured = policies.takeIf { it.isNotEmpty() }
        for (topic in ordered) {
            val explicit = configured?.get(topicKey(channel, topic.name)) ?: TopicVisibility.Default
            val row = Entry(topic, explicit, explicit.effective(channelMuted))
            if (row.visibility == TopicVisibility.Muted) muted.add(row) else add(row)
        }
        addAll(muted)
    }

    fun matching(filter: TopicFilter, emptyLabel: String): List<Entry> {
        if (filter.view == TopicView.All && filter.status == TopicStatus.Any && filter.query.isBlank()) return rows
        return rows.filter { filter.matches(it.topic, it.explicit, emptyLabel) }
    }
}
