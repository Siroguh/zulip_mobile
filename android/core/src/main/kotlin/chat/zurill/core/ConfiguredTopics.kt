package chat.zurill.core

/** Preserve the original spelling, even when a topic has no messages in the local window. */
data class ConfiguredTopic(val channel: Long, val name: String, val visibility: TopicVisibility, val updated: Long? = null) {
    val key = topicKey(channel, name)
}

fun Conversation.Thread.setting(value: TopicVisibility, updated: Long? = null) = ConfiguredTopic(channel.id, topic, value, updated)

data class TopicSettings(val entries: Map<String, ConfiguredTopic> = emptyMap()) {
    val policies = entries.mapValues { it.value.visibility }

    fun apply(changes: List<ConfiguredTopic>) = TopicSettings(buildMap {
        putAll(this@TopicSettings.entries)
        for (row in changes) {
            if (row.visibility == TopicVisibility.Default) remove(row.key) else put(row.key, row)
        }
    })
}

data class TopicBrowser(val query: String = "", val filter: TopicVisibility? = null, val byChannel: Boolean = false,
                        val position: BrowserPosition? = null)

/** Prepare joined topics once per live snapshot. Only build a sort order when selected. */
class ConfiguredTopicList(settings: TopicSettings, subscriptions: Map<Long, Subscription>, empty: String) {
    internal class Parent(val subscription: Subscription) {
        val label = "#${subscription.channel.name}"
        val title = subscription.channel.name.lowercase()
    }
    class Entry internal constructor(val topic: ConfiguredTopic, internal val channel: Parent, internal val label: String) {
        val subscription get() = channel.subscription
        internal val title = label.lowercase()
    }

    private val entries = buildList {
        val channels = mutableMapOf<Long, Parent?>()
        for (row in settings.entries.values) {
            if (row.channel !in channels) channels[row.channel] = subscriptions[row.channel]?.let(::Parent)
            val channel = channels[row.channel] ?: continue
            add(Entry(row, channel, row.name.ifEmpty { empty }))
        }
    }
    private val alphabetical = compareBy<Entry> { it.channel.title }.thenBy { it.title }
    private val byChannel by lazy { entries.sortedWith(alphabetical) }
    private val byChange by lazy { entries.sortedWith(compareByDescending<Entry> { it.topic.updated }.then(alphabetical)) }

    fun matching(browser: TopicBrowser): List<Entry> {
        val ordered = if (browser.byChannel) byChannel else byChange
        if (browser.filter == null && browser.query.isBlank()) return ordered
        val words = browser.query.split(whitespace).filter(String::isNotEmpty)
        return ordered.filter { row ->
            (browser.filter == null || row.topic.visibility == browser.filter) && words.all { word ->
                row.channel.label.contains(word, true) || row.label.contains(word, true)
            }
        }
    }

    private companion object { val whitespace = Regex("\\s+") }
}

fun TopicVisibility.supported(level: Int) = when (this) {
    TopicVisibility.Followed -> level >= 219
    TopicVisibility.Unmuted -> level >= 170
    TopicVisibility.Muted, TopicVisibility.Default -> level >= 134
}
