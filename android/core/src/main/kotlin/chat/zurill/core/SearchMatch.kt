package chat.zurill.core

import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/** Presentation only. Never use highlighted HTML to address a conversation or edit a message. */
data class SearchMatch(val content: String?, val subject: String?) {
    internal fun topicRanges(topic: String): List<IntRange> {
        if (subject == null || topic.isEmpty()) return emptyList()
        val ranges = mutableListOf<IntRange>()
        val text = StringBuilder()
        for (node in Jsoup.parseBodyFragment(subject).body().childNodes()) {
            when {
                node is TextNode -> text.append(node.wholeText)
                node is Element && node.normalName() == "span" && node.hasClass("highlight") -> {
                    val start = text.length
                    text.append(node.wholeText())
                    if (text.length > start) ranges.add(start until text.length)
                }
                else -> return emptyList()
            }
        }
        return if (text.toString() == topic) ranges else emptyList()
    }

    companion object {
        /** Local literal matching for offline messages. Never search or rewrite HTML attributes. */
        fun literal(html: String, topic: String, phrase: String): SearchMatch? {
            if (phrase.isBlank()) return null
            fun highlight(root: Element): String? {
                var found = false
                for (node in root.getAllElements().flatMap { it.textNodes() }) {
                    val text = node.wholeText
                    var start = 0
                    while (true) {
                        val index = text.indexOf(phrase, start, ignoreCase = true)
                        if (index < 0) break
                        if (index > start) node.before(TextNode(text.substring(start, index)))
                        start = index + phrase.length
                        node.before(Element("span").addClass("highlight").text(text.substring(index, start)))
                    }
                    if (start > 0) {
                        node.text(text.substring(start))
                        found = true
                    }
                }
                return if (found) root.html() else null
            }
            val doc = Jsoup.parseBodyFragment(html)
            doc.outputSettings().prettyPrint(false)
            val content = highlight(doc.body())
            val subject = highlight(doc.createElement("div").text(topic))
            return if (content == null && subject == null) null else SearchMatch(content, subject)
        }
    }
}
