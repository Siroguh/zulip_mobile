package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class TopicListTest {
    @Test fun `activity ordering shares the original list when possible and preserves ties in either order`() {
        val source = listOf(Topic("✔ Released", 9), Topic("Planning", 8), Topic("Draft", 8), Topic("✔ Previous", 7))
        assertSame(source, source.orderedBy(Setting.TopicOrder.Recent))
        val split = source.orderedBy(Setting.TopicOrder.ResolvedLast)
        assertEquals(listOf(source[1], source[2], source[0], source[3]), split)
        assertSame(split, split.orderedBy(Setting.TopicOrder.ResolvedLast))
        val unsorted = listOf(source[3], source[1], source[0], source[2])
        assertEquals(source, unsorted.orderedBy(Setting.TopicOrder.Recent))
        assertEquals(split, unsorted.orderedBy(Setting.TopicOrder.ResolvedLast))
    }

    @Test fun `typing and switching views look up each topic policy only once across ten thousand topics`() {
        val source = List(10_000) { Topic("Feature #$it", 10_000L - it) }
        var lookups = 0
        val settings = mapOf("channel:20:feature #9999" to TopicVisibility.Followed, "channel:20:feature #0" to TopicVisibility.Muted)
        val policies = object : Map<String, TopicVisibility> by settings {
            override fun get(key: String): TopicVisibility? {
                lookups++
                return settings[key]
            }
        }
        val list = TopicList(source, 20, false, policies)
        fun rows(view: TopicView, text: String = "") = list.matching(TopicFilter(view, query = text), "general chat")
        val all = rows(TopicView.All)
        assertSame(all, rows(TopicView.All, "  "))
        assertSame(source.first(), all.last().topic)
        assertSame(all.last(), rows(TopicView.Muted).single())
        assertSame(source.last(), rows(TopicView.Followed, "9999 feAT").single().topic)
        assertEquals(9999, rows(TopicView.NotFollowed).size)
        assertTrue(rows(TopicView.Standard, "#0").isEmpty())
        assertTrue(rows(TopicView.All, "missing").isEmpty())
        assertEquals(source.size, lookups)
    }

    @Test fun `a muted channel keeps ordinary topics in Standard and puts followed and unmuted exceptions first`() {
        val topics = listOf(Topic("✔ Done", 5), Topic("Draft", 4), Topic("Quiet", 3), Topic("", 2), Topic("✔ Previous", 1))
        val policies = mapOf(topicKey(20, "✔ Done") to TopicVisibility.Followed, topicKey(20, "Quiet") to TopicVisibility.Muted,
            topicKey(20, "") to TopicVisibility.Unmuted)
        val ordered = topics.orderedBy(Setting.TopicOrder.ResolvedLast)
        val list = TopicList(ordered, 20, true, policies)
        fun rows(filter: TopicFilter) = list.matching(filter, "general chat")
        assertEquals(listOf(2L, 5L, 4L, 3L, 1L), rows(TopicFilter()).map { it.topic.lastMessageId })
        val standard = rows(TopicFilter(TopicView.Standard))
        assertEquals(listOf(2L, 5L, 4L, 1L), standard.map { it.topic.lastMessageId })
        assertEquals(TopicVisibility.Muted, standard.last().visibility)
        assertSame(standard.first(), rows(TopicFilter(query = "chat:GEN")).single())
        assertSame(standard.last(), rows(TopicFilter(TopicView.NotFollowed, TopicStatus.Resolved)).single())
        assertEquals("Quiet", rows(TopicFilter(TopicView.Muted)).single().topic.name)
        val changed = TopicList(ordered, 20, false, emptyMap()).matching(TopicFilter(), "general chat")
        assertEquals(ordered, changed.map { it.topic })
        assertTrue(changed.all { it.visibility == TopicVisibility.Default })
    }
}
