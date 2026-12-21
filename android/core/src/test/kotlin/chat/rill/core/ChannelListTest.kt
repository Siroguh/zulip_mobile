package chat.rill.core

import org.junit.Assert.*
import org.junit.Test

class ChannelListTest {
    private val active = listOf(ChannelFolder(2, "Product"), ChannelFolder(1, "Community"))
    private val pin = Subscription(Channel(10, "Updates"), ChannelOptions(pinned = true), folder = 2)
    private val design = Subscription(Channel(20, "Design"), folder = 2)
    private val quiet = Subscription(Channel(30, "Archive"), ChannelOptions(muted = true), folder = 2)
    private val other = Subscription(Channel(40, "General"), folder = 3)
    private val help = Subscription(Channel(50, "Help"), folder = 1)
    private val ordered = Workspace(subscriptions = listOf(other, quiet, help, design, pin).associateBy { it.channel.id }).orderedSubscriptions

    @Test fun `pins stay above server ordered folders and keep matching even with grouping off`() {
        val list = ChannelList(ordered, active, grouped = true)
        val all = list.matching("")
        assertSame(all, list.matching("  "))
        assertEquals(listOf(pin), all.pinned)
        assertEquals(active + null, all.sections.map { it.folder })
        assertEquals(listOf(listOf(design, quiet), listOf(help), listOf(other)), all.sections.map { it.rows })
        val product = list.matching("  PrOD ")
        assertEquals(listOf(pin), product.pinned)
        assertSame(all.sections.first(), product.sections.single())
        assertEquals(listOf(design), list.matching("des").sections.single().rows)
        assertTrue(list.matching("missing").empty)
        assertFalse(list.matching("updates").empty)
        val flat = ChannelList(ordered, active, grouped = false)
        assertEquals(ordered.drop(1), flat.matching("").sections.single().rows)
        assertEquals(listOf(pin), flat.matching("Product").pinned)
        assertEquals(listOf(design, quiet), flat.matching("Product").sections.single().rows)
        val moved = ChannelList(listOf(design.copy(folder = 1)), active.drop(1), grouped = true)
        assertTrue(moved.matching("Product").empty)
        assertEquals(design.channel, moved.matching("community").sections.single().rows.single().channel)
    }

    @Test fun `filtering ten thousand channels never traverses the ordered source again`() {
        var visits = 0
        val source = object : AbstractList<Subscription>() {
            override val size = 10_000
            override fun get(index: Int): Subscription {
                visits++
                return Subscription(Channel(index.toLong() + 1, "Channel $index"), folder = if (index % 2 == 0) 1 else 2)
            }
        }
        val list = ChannelList(source, active, grouped = true)
        assertEquals(5000, list.matching("product").sections.single().rows.size)
        for (text in listOf("Ch", "chan", "channel", "channel 9")) assertEquals(2, list.matching(text).sections.size)
        assertEquals(10000L, list.matching("9999").sections.single().rows.single().channel.id)
        assertEquals(source.size, visits)
    }
}
