package chat.rill.core

enum class TopicView { All, Standard, Followed, NotFollowed, Muted }
enum class TopicStatus { Any, Unresolved, Resolved }

private val separators = Regex("[\\s:/_\\-]+")

/** A muted channel still shows its ordinary topics in Standard view. Only explicit mutes count here. */
data class TopicFilter(val view: TopicView = TopicView.All, val status: TopicStatus = TopicStatus.Any, val query: String = "") {
    private val words = query.split(separators).filter(String::isNotEmpty)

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
        return if (words.isEmpty()) label.contains(query.trim(), true) else words.all { label.contains(it, true) }
    }
}
