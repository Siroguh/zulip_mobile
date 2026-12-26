package chat.zurill.core

/** New-user defaults have their own endpoint and support matrix. Presence in personal
 * settings alone does not make a preference configurable for future members. */
fun Preference.supportsDefault(level: Int): Boolean = when (this) {
    Preference.ProfileZone, Preference.Language, Preference.LoginEmails, Preference.Marketing, Preference.PrivateExport -> false
    Preference.Clock24 -> level >= 99
    Preference.EscapeHome -> level >= 107
    Preference.EmailVisibility -> level >= 163
    Preference.EmailSubject -> level >= 168
    Preference.WebRead -> level >= 175
    // Earlier servers use different numeric values for the desktop badge choices.
    Preference.DesktopBadge -> level >= 227
    Preference.ChannelView -> level >= 269
    Preference.SuggestZone -> level >= 329
    Preference.ChannelFolders -> level >= 411
    Preference.InboxFolders -> level >= 431
    Preference.TopicOrder -> level >= 525
    else -> level >= maxOf(96, since)
}

fun PreferenceState.newUserSettings(): PreferenceState = copy(values = values.filter { (key, value) ->
    key.supportsDefault(featureLevel) && available(key) && when (value) {
        is Setting.EmojiSet -> canChooseEmoji
        is Setting.ChannelView -> value in channelChoices
        is Setting.Sound -> value.name in notifications?.sounds.orEmpty()
        else -> true
    }
})
