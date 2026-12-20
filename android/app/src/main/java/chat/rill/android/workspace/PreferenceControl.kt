package chat.rill.android.workspace

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import chat.rill.android.R
import chat.rill.core.*

@Composable
internal fun Setting.description(): String = when (this) {
    is Setting.Toggle -> stringResource(if (enabled) R.string.enabled else R.string.disabled)
    is Setting.EmojiSet -> stringResource(label)
    is Setting.EmailAudience -> stringResource(label)
    is Setting.Home -> stringResource(label)
    is Setting.ChannelView -> stringResource(label)
    is Setting.TopicOrder -> stringResource(label)
    is Setting.ChannelCounts -> stringResource(label)
    is Setting.Read -> stringResource(label)
    is Setting.Policy -> stringResource(label)
    is Setting.Sound -> name
    is Setting.Delay -> delayLabel(seconds)
    is Setting.TimeZone -> id
}

/** Use the same choices and wording in personal settings and the new-user editor. */
@Composable
internal fun PreferenceControl(state: PreferenceState, key: Preference, value: Setting, label: Int, enabled: Boolean,
                               change: (Setting) -> Unit) {
    val choices: List<Setting> = when (value) {
        is Setting.Toggle -> return Option(value.enabled, label, enabled) { change(Setting.Toggle(it)) }
        is Setting.Delay -> return EmailBatching(value, enabled, change)
        is Setting.EmojiSet -> state.emojiChoices
        is Setting.EmailAudience -> Setting.EmailAudience.entries
        is Setting.Home -> Setting.Home.entries
        is Setting.ChannelView -> state.channelChoices
        is Setting.TopicOrder -> Setting.TopicOrder.entries
        is Setting.ChannelCounts -> Setting.ChannelCounts.entries
        is Setting.Read -> Setting.Read.entries
        is Setting.Policy -> key.policies
        is Setting.Sound -> state.notifications?.sounds.orEmpty().map(Setting::Sound)
        is Setting.TimeZone -> return // Profile-only picker in TimeSettings.
    }
    SelectSetting(label, value, choices, enabled, { it.description() }, change)
}
