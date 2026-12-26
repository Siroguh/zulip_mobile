package chat.zurill.core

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

    private fun policy(value: Setting.Policy, level: Int = 323) =
        PreferenceState(mapOf(Preference.InactiveChannels to value), featureLevel = level)

    @Test fun `automatic counts every subscription before filtering and only hides known inactive channels with complete reads`() {
        val channels = (1L..20L).associateWith { id ->
            Subscription(Channel(id, "channel $id"), ChannelOptions(pinned = id == 1L, muted = id == 2L),
                recentlyActive = when (id) { 3L -> null; 4L -> true; else -> false })
        }
        val unread = UnreadRevision(listOf(10L)).row(Conversation.Thread(channels.getValue(2).channel, "muted"))
        val state = Workspace(subscriptions = channels, unreads = Change.Unreads(listOf(unread)))
        val auto = policy(Setting.Policy.Automatic)
        val always = policy(Setting.Policy.Always)
        assertEquals((5L..20L).toSet(), state.inactiveChannelIds(auto))
        val smaller = state.copy(subscriptions = channels - 20L)
        assertTrue(smaller.inactiveChannelIds(auto).isEmpty())
        assertEquals((5L..19L).toSet(), smaller.inactiveChannelIds(always))
        assertTrue(state.inactiveChannelIds(policy(Setting.Policy.Never)).isEmpty())
        assertTrue(state.inactiveChannelIds(policy(Setting.Policy.Always, 322)).isEmpty())
        assertTrue(state.inactiveChannelIds(PreferenceState(featureLevel = 530)).isEmpty())
        assertTrue(state.copy(unreads = null).inactiveChannelIds(always).isEmpty())
        assertTrue(state.copy(unreads = Change.Unreads(emptyList(), incomplete = true)).inactiveChannelIds(always).isEmpty())
    }

    @Test fun `inactive sections include otherwise empty folders and search bypasses them without changing disclosure`() {
        val inactive = setOf(quiet.channel.id, help.channel.id, other.channel.id)
        val list = ChannelList(ordered, active, grouped = true)
        val groups = list.matching(" ", inactive).sections
        assertEquals(active + null, groups.map { it.folder })
        assertEquals(listOf(2, 1, 1), groups.map { it.size })
        assertEquals(listOf(listOf(design), emptyList(), emptyList()), groups.map { it.rows })
        assertEquals(listOf(quiet, help, other), groups.flatMap { it.inactive })
        val filter = ChannelFilter(foldedFolders = setOf(1L)).toggleInactive(groups.first().inactiveKey(true))
            .toggleInactive(groups.last().inactiveKey(true))
        assertEquals(setOf(0L, 2L), filter.revealedInactive)
        assertEquals(listOf(help), list.matching("community", inactive).sections.single().rows)
        assertEquals(listOf(quiet), list.matching("ArCh", inactive).sections.single().rows)
        assertEquals(listOf(design, quiet), list.matching("product", inactive).sections.single().rows)
        assertTrue(list.matching("Alumni", inactive).empty)
        val flat = ChannelList(ordered, active, grouped = false)
        val section = flat.matching("", inactive).sections.single()
        assertFalse(section.inactiveKey(false) in filter.revealedInactive)
        assertEquals(ordered.filter { it.channel.id in inactive }, section.inactive)
        assertEquals(listOf(design, quiet), flat.matching("product", inactive).sections.single().rows)
        assertEquals(ChannelFilter(foldedFolders = setOf(1L)), filter.toggleInactive(2L).toggleInactive(0L))
    }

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
