package chat.zurill.android.workspace

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import chat.zurill.android.R
import chat.zurill.core.*

@Composable
internal fun Setting.description(): String = when (this) {
    is Setting.Theme -> stringResource(when (this) {
        Setting.Theme.System -> R.string.follow_system
        Setting.Theme.Dark -> R.string.theme_dark
        Setting.Theme.Light -> R.string.theme_light
    })
    is Setting.FontSize -> stringResource(if (px == 16) R.string.font_default else R.string.font_px, px)
    is Setting.LineSpacing -> stringResource(if (percent == 140) R.string.spacing_default else R.string.spacing_percent, percent)
    is Setting.UserList -> stringResource(when (this) {
        Setting.UserList.Compact -> R.string.list_compact
        Setting.UserList.Status -> R.string.list_status
        Setting.UserList.Avatar -> R.string.list_avatar
    })
    is Setting.Playback -> stringResource(when (this) {
        Setting.Playback.Always -> R.string.policy_always
        Setting.Playback.Hover -> R.string.on_hover
        Setting.Playback.Never -> R.string.policy_never
    })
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
    is Setting.Language -> code
}

/** Use the same choices and wording in personal settings and the new-user editor. */
@Composable
internal fun PreferenceControl(state: PreferenceState, key: Preference, value: Setting, label: Int, enabled: Boolean,
                               change: (Setting) -> Unit) {
    val choices: List<Setting> = when (value) {
        is Setting.Theme -> Setting.Theme.entries
        is Setting.UserList -> Setting.UserList.entries
        is Setting.Playback -> Setting.Playback.entries
        is Setting.FontSize -> Setting.FontSize.choices
        is Setting.LineSpacing -> Setting.LineSpacing.choices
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
        is Setting.TimeZone, is Setting.Language -> return // These have their own searchable pickers.
    }
    SelectSetting(label, value, choices, enabled, { it.description() }, change)
}
