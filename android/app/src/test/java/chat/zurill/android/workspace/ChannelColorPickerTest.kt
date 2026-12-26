package chat.zurill.android.workspace

import chat.zurill.core.*
import org.junit.Assert.*
import org.junit.Test

class ChannelColorPickerTest {
    private val channel = Channel(20, "design")

    @Test fun `each named swatch can replace incomplete input and is recognized regardless of case`() {
        val panel = ChannelPanel.Options(Subscription(channel), ChannelOptions(color = "#12"))
        assertFalse(panel.valid)
        val swatches = ChannelSwatch.entries
        assertEquals(12, swatches.size)
        assertEquals(swatches.size, swatches.distinctBy { it.label }.size)
        for (swatch in swatches) {
            val picked = panel.copy(input = panel.chooseColor(swatch))
            assertTrue(picked.valid)
            assertEquals(swatch, swatches.single { it.matches(picked.input.color.uppercase()) })
            assertEquals(panel.original.options, picked.chooseColor(null))
        }
    }

    @Test fun `undo restores the exact custom color without reverting other staged preferences`() {
        val saved = ChannelOptions(color = "#6996Cf")
        val edited = saved.copy(pinned = true, muted = true, alerts = mapOf(ChannelAlert.Push to false),
            topicOrder = Setting.TopicOrder.ResolvedLast)
        val panel = ChannelPanel.Options(Subscription(channel, saved), edited)
        assertTrue(ChannelSwatch.entries.none { it.matches(saved.color) })
        val picked = panel.copy(input = panel.chooseColor(ChannelSwatch.Blue))
        assertEquals(edited.copy(color = "#4f8de4"), picked.input)
        assertEquals(edited, picked.chooseColor(null))
        assertEquals(saved, picked.original.options)
    }

    @Test fun `returning to the original swatch does not stage a case only write`() {
        val panel = ChannelPanel.Options(Subscription(channel, ChannelOptions(color = "#4F8DE4")))
        val changed = panel.copy(input = panel.chooseColor(ChannelSwatch.Red))
        assertTrue(changed.valid)
        assertFalse(changed.copy(input = changed.chooseColor(ChannelSwatch.Blue)).valid)
    }
}
