package chat.zurill.core

import java.net.URI

/** A server linkifier match in the topic name, independent of links in message bodies. */
data class TopicUrl private constructor(val label: String, val url: String) {
    companion object {
        fun parse(topic: String, label: String?, url: String): TopicUrl? {
            if (topic.isEmpty() || url.length > LinkTemplate.MAX_URL || !url.webUrl()) return null
            if (label != null && (label.isBlank() || label !in topic)) return null
            val uri = runCatching { URI(url) }.getOrNull() ?: return null
            if (uri.host == null || uri.rawUserInfo != null || uri.rawAuthority.endsWith(':') ||
                uri.port != -1 && uri.port !in 1..65535) return null
            // Before feature level 46 only the URL was provided.
            return TopicUrl(label ?: uri.host, url)
        }
    }
}

fun List<Message>.topicUrls(chat: Conversation): List<TopicUrl> {
    if (chat !is Conversation.Thread) return emptyList()
    return lastOrNull { it.conversation.key == chat.key }?.topicUrls.orEmpty()
}
