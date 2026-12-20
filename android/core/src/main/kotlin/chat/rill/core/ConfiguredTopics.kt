package chat.rill.core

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

data class TopicBrowser(val query: String = "", val filter: TopicVisibility? = null, val byChannel: Boolean = false) {
    fun rows(settings: TopicSettings, subscriptions: Map<Long, Subscription>, empty: String): List<ConfiguredTopic> {
        val words = query.trim().split(Regex("\\s+")).filter(String::isNotEmpty)
        val alphabetical = compareBy<ConfiguredTopic> { subscriptions.getValue(it.channel).channel.name.lowercase() }
            .thenBy { it.name.ifEmpty { empty }.lowercase() }
        return settings.entries.values.filter { row ->
            val channel = subscriptions[row.channel]?.channel ?: return@filter false
            (filter == null || row.visibility == filter) && words.all { word ->
                "#${channel.name}".contains(word, true) || row.name.ifEmpty { empty }.contains(word, true)
            }
        }.sortedWith(if (byChannel) alphabetical else compareByDescending<ConfiguredTopic> { it.updated }.then(alphabetical))
    }
}

fun TopicVisibility.supported(level: Int) = when (this) {
    TopicVisibility.Followed -> level >= 219
    TopicVisibility.Unmuted -> level >= 170
    TopicVisibility.Muted, TopicVisibility.Default -> level >= 134
}
