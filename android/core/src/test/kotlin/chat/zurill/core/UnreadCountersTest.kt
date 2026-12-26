package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class UnreadCountersTest {
    private val me = Person(1, "Alex")
    private val design = Channel(10, "design")
    private val muted = Conversation.Thread(design, "Quiet")
    private val exception = Conversation.Thread(design, "Followed")
    private val rows = listOf(UnreadRow(muted, 1, 3, 3, 1), UnreadRow(exception, 4, 5, 2, 0))

    @Test fun `channel counters prefer unmuted exceptions and never inflate the home total`() {
        val state = Workspace(unreads = Change.Unreads(rows), subscriptions = mapOf(10L to Subscription(design, ChannelOptions(muted = true))))
        fun Workspace.counter(policy: Setting.ChannelCounts?) = channelCounters(inbox(me), policy)[10L]
        assertNull(state.counter(null))
        assertEquals(ChannelCounter(5, false), state.counter(Setting.ChannelCounts.All))
        assertEquals(ChannelCounter(5, true), state.counter(Setting.ChannelCounts.Unmuted))
        assertEquals(0, state.inbox(me)!!.total)
        val followed = state.copy(topicSettings = TopicSettings().apply(listOf(exception.setting(TopicVisibility.Followed))))
        assertEquals(ChannelCounter(2, false), followed.counter(Setting.ChannelCounts.Unmuted))
        assertEquals(ChannelCounter(2, true), followed.counter(Setting.ChannelCounts.None))
        assertEquals(2, followed.inbox(me)!!.total)
        val quiet = state.copy(subscriptions = mapOf(10L to Subscription(design)), topicSettings = TopicSettings().apply(
            listOf(muted.setting(TopicVisibility.Muted), exception.setting(TopicVisibility.Muted))))
        assertNull(quiet.counter(Setting.ChannelCounts.All))
        assertNull(state.copy(subscriptions = emptyMap()).counter(Setting.ChannelCounts.All))
    }

    @Test fun `channel and topic lists review different scopes and require the current listed topic`() {
        val channels = Workspace(screen = Screen.Home(Tab.Channels), mutesLoaded = true, unreads = Change.Unreads(rows),
            subscriptions = mapOf(10L to Subscription(design, ChannelOptions(muted = true))))
        val channel = Feed.ChannelHistory(design)
        val topic = Feed.Chat(muted)
        assertEquals(rows, channels.counterRead(channel, 155)?.rows)
        assertNull(channels.counterRead(topic, 525))
        val topics = channels.copy(screen = Screen.Topics(design), topics = listOf(Topic(muted.topic, 3)))
        assertEquals(0, topics.inbox(me)!!.total)
        assertEquals(3, topics.topicUnread(muted)?.count)
        assertNull(topics.copy(subscriptions = emptyMap()).topicUnread(muted))
        assertEquals(rows.take(1), topics.counterRead(topic, 525)?.rows)
        assertNull(topics.counterRead(channel, 525))
        assertNull(topics.counterRead(Feed.Chat(exception), 525))
        assertNull(topics.copy(screen = Screen.Topics(Channel(11, "other"))).counterRead(topic, 525))
        val general = muted.copy(topic = "")
        val empty = topics.copy(topics = listOf(Topic("", 3)), unreads = Change.Unreads(listOf(rows.first().copy(chat = general))))
        assertNull(empty.counterRead(Feed.Chat(general), 333))
        assertNotNull(empty.counterRead(Feed.Chat(general), 334))
    }

    @Test fun `home totals follow the configured destination even when inactive summaries are off`() {
        val counts = ViewCounters(BuiltInView.Feed, Screen.Home(Tab.Recent).navigationView, false, Inbox(rows, false))
        assertNull(counts.count(BuiltInView.Feed))
        assertNull(counts.count(BuiltInView.Recent))
        assertEquals(1, counts.count(BuiltInView.Mentions))
        assertEquals(5, counts.copy(summary = true).count(BuiltInView.Feed))
        assertEquals(5, counts.copy(active = Screen.Timeline().navigationView).count(BuiltInView.Feed))
        assertNull(counts.copy(active = Screen.Timeline(design).navigationView).count(BuiltInView.Feed))
        assertNull(counts.copy(summary = true, inbox = null).count(BuiltInView.Feed))
        assertEquals(5, counts.copy(summary = null).count(BuiltInView.Inbox))
        val settings = mapOf(Preference.ChannelCounts to Setting.ChannelCounts.None, Preference.HomeCount to Setting.Toggle(false))
        fun supported(level: Int) = settings.keys.filter { PreferenceState(settings, featureLevel = level).available(it) }
        assertTrue(supported(209).isEmpty())
        assertEquals(listOf(Preference.ChannelCounts), supported(210))
        assertEquals(listOf(Preference.ChannelCounts), supported(397))
        assertEquals(settings.keys, supported(398).toSet())
    }
}
