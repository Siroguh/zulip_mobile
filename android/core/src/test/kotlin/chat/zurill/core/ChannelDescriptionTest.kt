package chat.zurill.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ChannelDescriptionTest {
    private val info = ChannelInfo(Channel(10, "Design"))

    @Test fun `immediate channel matches defer HTML and merge only visible labels in directory order`() = runBlocking {
        val cold = info.copy(renderedDescription = """<p><a href="https://hidden.example">Notes</a></p>""")
        val named = ChannelInfo(Channel(12, "Notes"), renderedDescription = "<p>Not needed</p>")
        val hidden = ChannelInfo(Channel(13, "Plans"), description = "Notes", renderedDescription = """
            <div class="spoiler-block"><div class="spoiler-header">Roadmap</div><div class="spoiler-content">Notes</div></div>""")
        val plain = ChannelInfo(Channel(14, "Research"), description = "Field notes")
        val rows = listOf(cold, named, hidden, plain)
        assertSame(rows, ChannelSearch(rows, " ").rows)
        val first = ChannelSearch(rows, " notes ")
        assertTrue(first.searching)
        assertEquals(listOf(named, plain), first.rows)
        assertEquals(listOf(null, null, null, "Field notes"), rows.map { it.cachedDescription })
        val expected = listOf(cold, named, plain)
        assertEquals(expected, first.complete())
        assertNull(named.cachedDescription)
        val next = ChannelSearch(rows, "NOTES")
        assertFalse(next.searching)
        assertSame(next.rows, next.complete())
        assertEquals(expected, next.rows)
        assertTrue(ChannelSearch(rows, "hidden").complete().isEmpty())
    }

    @Test fun `large discovery sorts unjoined names and skips HTML for a name match`() = runBlocking {
        val channels = (10000L downTo 1).map { id ->
            ChannelInfo(Channel(id, (if (id % 2 == 0L) "team" else "Team") + id.toString().padStart(5, '0')),
                renderedDescription = "<p>Notes</p>")
        }
        val sorted = channels.forDiscovery(setOf(2L, 10_000L)).available
        assertEquals((1L..9999L).filterNot { it == 2L }, sorted.map { it.channel.id })
        val matches = ChannelSearch(sorted, "team")
        assertFalse(matches.searching)
        assertEquals(sorted, matches.complete())
        assertTrue(sorted.all { it.cachedDescription == null })
    }

    @Test fun `discovery orders available channels by known counts then name and keeps zero ahead of unknown`() = runBlocking {
        val rows = listOf(
            ChannelInfo(Channel(1, "beta"), weeklyTraffic = 12, subscriberCount = 0),
            ChannelInfo(Channel(2, "Alpha"), weeklyTraffic = 12, subscriberCount = 6),
            ChannelInfo(Channel(3, "Delta"), weeklyTraffic = 0, subscriberCount = null),
            ChannelInfo(Channel(4, "Community"), weeklyTraffic = null, subscriberCount = 8, webPublic = true),
            ChannelInfo(Channel(5, "Joined"), weeklyTraffic = 99, subscriberCount = 88),
            ChannelInfo(Channel(6, "Private", private = true), weeklyTraffic = 100, subscriberCount = 75),
        )
        val directory = rows.forDiscovery(setOf(5L))
        fun ids(order: DiscoveryOrder) = directory.rows(DiscoveryFilter(order = order)).map { it.channel.id }
        assertEquals(listOf(2L, 1L, 4L, 3L), ids(DiscoveryOrder.Name))
        assertEquals(listOf(2L, 1L, 3L, 4L), ids(DiscoveryOrder.Activity))
        assertEquals(listOf(4L, 2L, 1L, 3L), ids(DiscoveryOrder.Subscribers))
        assertSame(directory.available, directory.rows(DiscoveryFilter()))
        val legacy = listOf(info).forDiscovery(emptySet())
        assertEquals(listOf(DiscoveryOrder.Name), DiscoveryOrder.entries.filter(legacy::supports))
        assertSame(legacy.available, legacy.rows(DiscoveryFilter(order = DiscoveryOrder.Activity)))
    }

    @Test fun `folder filter and deferred description search preserve discovery order without parsing excluded channels`() = runBlocking {
        val product = ChannelFolder(1, "Product")
        val other = ChannelFolder(2, "Events")
        val folders = listOf(product, other)
        val cold = info.copy(folder = 1, weeklyTraffic = 27, renderedDescription = "<p>Notes</p>")
        val named = ChannelInfo(Channel(11, "Daily notes"), folder = 1, weeklyTraffic = 1)
        val excluded = ChannelInfo(Channel(12, "Tasks"), folder = 2, renderedDescription = "<p>Notes</p>")
        val plain = ChannelInfo(Channel(13, "Other"), description = "Notes")
        val directory = listOf(named, plain, excluded, cold).forDiscovery(emptySet())
        val filter = DiscoveryFilter(RecentFolder(product.id), DiscoveryOrder.Activity)
        val rows = directory.rows(filter)
        assertEquals(listOf(cold, named), rows)
        val folderMatch = ChannelSearch(rows, "pRod", folders)
        assertFalse(folderMatch.searching)
        assertEquals(rows, folderMatch.rows)
        assertNull(cold.cachedDescription)
        val search = ChannelSearch(rows, "notes", folders)
        assertEquals(listOf(named), search.rows)
        assertEquals(rows, search.complete())
        assertNull(excluded.cachedDescription)
        assertEquals(listOf(plain), directory.rows(filter.copy(folder = RecentFolder(null))))
        assertTrue(directory.rows(filter.copy(folder = RecentFolder(3))).isEmpty())
        assertTrue(ChannelSearch(rows, "Product", listOf(product.copy(archived = true))).complete().isEmpty())
    }

    @Test fun `browse search excludes spoiler text and URL targets while keeping visible labels`() {
        val item = info.copy(description = "[Handbook](https://hidden.example) secret", renderedDescription = """
            <p><a href="https://hidden.example">Handbook</a></p>
            <div class="spoiler-block"><div class="spoiler-header">Notes</div><div class="spoiler-content">secret</div></div>
        """.trimIndent())
        assertTrue(item.matches("handbook"))
        assertTrue(item.matches("notes"))
        assertFalse(item.matches("hidden"))
        assertFalse(item.matches("secret"))
        assertTrue(item.matches("design"))
    }

    @Test fun `descriptions keep file links without loading inline images or website cards`() {
        val html = """<p><img class="inline-image" alt="Plan" data-original-src="/user_uploads/1/a.png" src="/thumb"></p>
            <div class="message_inline_image"><a href="/user_uploads/1/b.png"><img src="/thumb"></a></div>
            <div class="message_embed"><a href="https://example.org">Example</a></div>"""
        val body = info.copy(renderedDescription = html).descriptionBody()!!
        assertTrue(body.blocks.all { it is Block.Paragraph })
        assertTrue(body.previewRuns.none { it.image != null })
        assertEquals(setOf("/user_uploads/1/a.png", "/user_uploads/1/b.png", "https://example.org"), body.visibleLinks())
        assertEquals("Plan", body.previewRuns.first().text)
        assertTrue(MessageBody(html).previewRuns.any { it.image != null })
    }

    @Test fun `editing counts Unicode code points and keeps the full overlong input`() {
        val edit = ChannelPanel.Edit(info, info.copy(description = "📌"), nameLimit = 6, descriptionLimit = 1)
        assertTrue(edit.valid)
        assertFalse(edit.copy(input = edit.input.copy(channel = Channel(10, "Design📌"))).valid)
        val long = edit.copy(input = edit.input.copy(description = "📌a"))
        assertTrue(long.descriptionTooLong)
        assertFalse(long.valid)
        assertEquals("📌a", long.input.description)
    }
}
