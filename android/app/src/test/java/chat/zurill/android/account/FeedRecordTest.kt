package chat.zurill.android.account

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class FeedRecordTest {
    @Test fun `typed filters folds scopes and exact audiences round trip independently`() {
        val place = ReadingPlace()
        val hit = ReadingPlace(message = 77)
        val offset = BrowserPosition(0, 51, "dm:2,3")
        val query = "is:unread \"diseño móvil\""
        val records = listOf(
            FeedPlace(place, FeedView.Recent(RecentFilter())),
            FeedPlace(place, FeedView.Recent(RecentFilter(RecentTopics.Followed, RecentFolder(null), false, true, true, "azul")),
                BrowserPosition(11, 3, "channel:10:a:b"), 225),
            FeedPlace(ReadingPlace(Tab.Channels), FeedView.Channels(ChannelFilter("red", setOf(9L), setOf(-1L, 0L, 4L)))),
            FeedPlace(ReadingPlace(Tab.Channels, 14), FeedView.Topics(TopicFilter(TopicView.Standard, TopicStatus.Resolved, "✓"))),
            FeedPlace(ReadingPlace(Tab.Direct), FeedView.Direct("Andrea")),
            FeedPlace(place, FeedView.Inbox(InboxFilter(RecentTopics.All, "filtro", setOf(2L), setOf(3L)))),
            FeedPlace(hit, FeedView.Results(query, true, null), offset),
            FeedPlace(hit, FeedView.Results("with:77", false, setOf(1L, 2L, 3L)), offset),
            FeedPlace(hit, FeedView.Results("with:77", false, emptySet()), offset.copy(conversation = "channel:10:")),
            FeedPlace(place, FeedView.Results(query, false, null)),
            FeedPlace(hit.copy(tab = Tab.Direct), FeedView.Thread, offset),
            FeedPlace(hit.copy(tab = Tab.Direct), FeedView.Timeline, offset),
        )
        for (record in records) {
            assertEquals(record, FeedRecord.decode(requireNotNull(FeedRecord.encode(record))))
            assertFalse(record.toString().contains(query))
        }
    }

    @Test fun `older channel bookmarks start with inactive sections closed`() {
        val old = """{"version":1,"tab":"Channels","view":"channels","query":"red","folders":[9],"window":75}"""
        assertEquals(FeedView.Channels(ChannelFilter("red", setOf(9L))), FeedRecord.decode(old.toByteArray()).view)
    }

    @Test fun `ignore unknown versions invalid offsets and partial or oversized records`() {
        val record = FeedPlace(ReadingPlace(message = 7), FeedView.Results("private", true, null), BrowserPosition(0, 2, "dm:1"))
        val text = String(requireNotNull(FeedRecord.encode(record)), Charsets.UTF_8)
        for (bad in listOf(text.replace("\"version\":1", "\"version\":2"), text.replace("\"offset\":2", "\"offset\":-1"),
            text.replace("dm:1", ""), text.dropLast(4))) {
            assertTrue(runCatching { FeedRecord.decode(bad.toByteArray()) }.isFailure)
        }
        assertNull(FeedRecord.encode(record.copy(view = FeedView.Direct("x".repeat(65_536)))))
    }
}
