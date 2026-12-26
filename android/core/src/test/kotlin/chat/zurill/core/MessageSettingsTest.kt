package chat.zurill.core

import org.junit.Assert.*
import org.junit.Test

class MessageSettingsTest {
    private val defaults = MessageSettings(true, HistoryAccess.All, MessageLimit.entries.associateWith { null })

    @Test fun `time limits can change individually without affecting disabled editing or relaxing other limits`() {
        val limited = defaults.applying(MessageSetting.Limit(MessageLimit.Delete, 120), 162)!!
        assertEquals(120, limited.seconds[MessageLimit.Delete])
        assertEquals(defaults, limited.applying(MessageSetting.Limit(MessageLimit.Delete, null), 162))
        val disabled = limited.applying(MessageSetting.Editing(false), 469)!!
        assertNull(disabled.applying(MessageSetting.Limit(MessageLimit.Edit, 30), 469))
        val moved = disabled.applying(MessageSetting.Limit(MessageLimit.Within, 3600), 469)!!
        assertEquals(120, moved.seconds[MessageLimit.Delete])
        assertEquals(3600, moved.seconds[MessageLimit.Within])
        assertNull(moved.seconds[MessageLimit.Across])
        assertFalse(moved.editing)
    }

    @Test fun `reject incomplete snapshots unsupported history and invalid or identical durations`() {
        val moves = MessageSetting.History(HistoryAccess.Moves)
        assertNull(defaults.applying(moves, 357))
        assertEquals(HistoryAccess.Moves, defaults.applying(moves, 358)?.history)
        assertNull(defaults.copy(seconds = emptyMap()).applying(moves, 358))
        assertNull(defaults.applying(MessageSetting.Editing(false), 161))
        for (invalid in listOf(null, 0, -1)) assertNull(defaults.applying(MessageSetting.Limit(MessageLimit.Across, invalid), 358))
    }
}
