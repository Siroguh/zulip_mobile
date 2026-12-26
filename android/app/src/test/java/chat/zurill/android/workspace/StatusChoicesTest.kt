package chat.zurill.android.workspace

import chat.zurill.android.R
import chat.zurill.core.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StatusChoicesTest {
    @Test fun `presets and quick choices use canonical Unicode identities even when a custom name matches`() = runBlocking {
        val custom = CustomEmoji("42", "calendar", "/user_avatars/1/emoji/images/42.png", null, false, 1)
        val choices = StatusChoices(EmojiIndex.load(EmojiCatalog(mapOf(custom.id to custom))))
        assertEquals(listOf(
            R.string.status_busy to Emoji("working_on_it", "1f6e0"),
            R.string.status_meeting to Emoji("calendar", "1f4c5"),
            R.string.status_commuting to Emoji("bus", "1f68c"),
            R.string.status_sick to Emoji("hurt", "1f915"),
            R.string.status_vacation to Emoji("palm_tree", "1f334"),
            R.string.status_remote to Emoji("house", "1f3e0"),
            R.string.status_office to Emoji("office", "1f3e2"),
        ), choices.presets)
        assertEquals(8, choices.quick.size)
        assertEquals(choices.presets.single { it.first == R.string.status_meeting }.second, choices.quick.first())
    }
}
