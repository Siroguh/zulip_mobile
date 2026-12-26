package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

private val Preference.property get() = when (this) {
    Preference.WebTheme -> "color_scheme"
    Preference.WebFont -> "web_font_size_px"
    Preference.WebSpacing -> "web_line_height_percent"
    Preference.FullWidth -> "fluid_layout_width"
    Preference.LeftUsers -> "left_side_userlist"
    Preference.InactiveChannels -> "demote_inactive_streams"
    Preference.UserList -> "user_list_style"
    Preference.AnimatedPreviews -> "web_animate_image_previews"
    Preference.HideAI -> "hide_ai_features"
    Preference.RightClickActions -> "web_right_click_opens_message_actions_menu"
    Preference.DraftSync -> "enable_drafts_synchronization"
    Preference.Language -> "default_language"
    Preference.Clock24 -> "twenty_four_hour_time"
    Preference.ReactionNames -> "display_emoji_reaction_users"
    Preference.Emoticons -> "translate_emoticons"
    Preference.EmojiSet -> "emojiset"
    Preference.StarCount -> "starred_message_counts"
    Preference.ChannelCounts -> "web_stream_unreads_count_display_policy"
    Preference.HomeCount -> "web_left_sidebar_unreads_count_summary"
    Preference.EnterSends -> "enter_sends"
    Preference.ProfileZone -> "timezone"
    Preference.SuggestZone -> "web_suggest_update_timezone"
    Preference.EmailVisibility -> "email_address_visibility"
    Preference.PrivateExport -> "allow_private_data_export"
    Preference.HomeView -> "web_home_view"
    Preference.EscapeHome -> "web_escape_navigates_to_home_view"
    Preference.GoToSent -> "web_navigate_to_sent_message"
    Preference.ChannelView -> "web_channel_default_view"
    Preference.TopicOrder -> "web_left_sidebar_topics_order"
    Preference.WebRead -> "web_mark_read_on_scroll_policy"
    Preference.ChannelFolders -> "web_left_sidebar_show_channel_folders"
    Preference.InboxFolders -> "web_inbox_show_channel_folders"
    Preference.DirectDesktop -> "enable_desktop_notifications"
    Preference.DirectSound -> "enable_sounds"
    Preference.DirectEmail -> "enable_offline_email_notifications"
    Preference.DirectPush -> "enable_offline_push_notifications"
    Preference.PushWhileOnline -> "enable_online_push_notifications"
    Preference.ChannelDesktop -> "enable_stream_desktop_notifications"
    Preference.ChannelSound -> "enable_stream_audible_notifications"
    Preference.ChannelEmail -> "enable_stream_email_notifications"
    Preference.ChannelPush -> "enable_stream_push_notifications"
    Preference.ChannelWildcard -> "wildcard_mentions_notify"
    Preference.FollowedDesktop -> "enable_followed_topic_desktop_notifications"
    Preference.FollowedSound -> "enable_followed_topic_audible_notifications"
    Preference.FollowedEmail -> "enable_followed_topic_email_notifications"
    Preference.FollowedPush -> "enable_followed_topic_push_notifications"
    Preference.FollowedWildcard -> "enable_followed_topic_wildcard_mentions_notify"
    Preference.AutoFollow -> "automatically_follow_topics_policy"
    Preference.AutoUnmute -> "automatically_unmute_topics_in_muted_streams_policy"
    Preference.FollowMentions -> "automatically_follow_topics_where_mentioned"
    Preference.ResolutionNotices -> "resolved_topic_notice_auto_read_policy"
    Preference.DesktopSound -> "notification_sound"
    Preference.DesktopPreview -> "pm_content_in_desktop_notifications"
    Preference.DesktopBadge -> "desktop_icon_count_display"
    Preference.EmailDelay -> "email_notifications_batching_period_seconds"
    Preference.EmailSubject -> "realm_name_in_email_notifications_policy"
    Preference.EmailPreview -> "message_content_in_email_notifications"
    Preference.Digest -> "enable_digest_emails"
    Preference.LoginEmails -> "enable_login_emails"
    Preference.Marketing -> "enable_marketing_emails"
}

private val legacyNames = mapOf(Preference.HomeView to "default_view", Preference.EscapeHome to "escape_navigates_to_default_view")

private val resolutionPolicies = mapOf("always" to Setting.Policy.Always, "except_followed" to Setting.Policy.ExceptFollowed,
    "never" to Setting.Policy.Never)

private fun Preference.decode(value: JsonElement?): Setting? {
    val field = value as? JsonPrimitive ?: return null
    return when {
        this == Preference.WebTheme -> Setting.Theme.entries.find { it.code == field.intOrNull }
        this == Preference.WebFont -> field.intOrNull?.let(Setting::FontSize)
        this == Preference.WebSpacing -> field.intOrNull?.let(Setting::LineSpacing)
        this == Preference.UserList -> Setting.UserList.entries.find { it.code == field.intOrNull }
        this == Preference.AnimatedPreviews -> Setting.Playback.entries.find { it.key == field.content }
        this == Preference.ProfileZone -> field.contentOrNull?.let(Setting::TimeZone)
        this == Preference.SuggestZone -> field.takeUnless { it.isString }?.booleanOrNull?.let(Setting::Toggle)
        this == Preference.Language -> zulipLanguage(field.contentOrNull)
        this == Preference.EmojiSet -> Setting.EmojiSet.entries.find { it.key == field.content }
        this == Preference.EmailVisibility -> Setting.EmailAudience.entries.find { it.code == field.intOrNull }
        this == Preference.HomeView -> when (field.content) {
            "recent", "recent_topics" -> Setting.Home.Recent
            "inbox" -> Setting.Home.Inbox
            "all_messages" -> Setting.Home.Combined
            else -> null
        }
        this == Preference.ChannelView -> Setting.ChannelView.entries.find { it.code == field.intOrNull }
        this == Preference.TopicOrder -> Setting.TopicOrder.entries.find { it.code == field.intOrNull }
        this == Preference.ChannelCounts -> Setting.ChannelCounts.entries.find { it.code == field.intOrNull }
        this == Preference.WebRead -> Setting.Read.entries.find { it.code == field.intOrNull }
        this == Preference.DesktopSound -> field.contentOrNull?.let(Setting::Sound)
        this == Preference.EmailDelay -> field.intOrNull?.let(Setting::Delay)
        this == Preference.ResolutionNotices -> resolutionPolicies[field.content]
        policies.isNotEmpty() -> field.intOrNull?.let { policies.getOrNull(it - 1) }
        else -> field.booleanOrNull?.let(Setting::Toggle)
    }
}

internal fun JsonObject.sounds() = (get("available_notification_sounds") as? JsonArray).orEmpty()
    .mapNotNull { (it as? JsonPrimitive)?.contentOrNull }.distinct()

internal fun JsonObject.emojiChoices() = (get("emojiset_choices") as? JsonArray).orEmpty()
    .mapNotNull { Preference.EmojiSet.decode((it as? JsonObject)?.get("key")) as? Setting.EmojiSet }.distinct()

internal fun JsonObject.preferences(canSummarize: Boolean) = Preference.entries.mapNotNull { key ->
    if (key == Preference.HideAI && !canSummarize) return@mapNotNull null
    key.decode(get(key.property) ?: legacyNames[key]?.let(::get))?.let { key to it }
}.toMap()

internal fun List<JsonObject>.preferenceUpdates(canSummarize: Boolean) = mapNotNull { event ->
    if (event.string("type") != "user_settings" || event.string("op") != "update") return@mapNotNull null
    val property = event.string("property") ?: return@mapNotNull null
    val key = Preference.entries.find { it.property == property || legacyNames[it] == property } ?: return@mapNotNull null
    if (key == Preference.HideAI && !canSummarize) return@mapNotNull null
    key.decode(event["value"])?.let { key to it }
}

internal suspend fun Api.setPreference(key: Preference, value: Setting) {
    if (featureLevel < key.since) throw ChatFailure(Problem.Forbidden)
    patchSettings(preferenceField(key, value))
}

internal suspend fun Api.setUserDefault(key: Preference, value: Setting) {
    if (!key.supportsDefault(featureLevel)) throw ChatFailure(Problem.Forbidden)
    form<JsonObject>("PATCH", "realm/user_settings_defaults", preferenceField(key, value)).requireApplied()
}

internal suspend fun Api.resetPreference(key: Preference, value: Setting, ids: List<Long>, preserve: Boolean) = withContext(Dispatchers.IO) {
    if (!key.canReset(featureLevel) || ids.isEmpty() || ids.any { it <= 0 } || ids.distinct().size != ids.size)
        throw ChatFailure(Problem.Forbidden)
    val targets = buildJsonObject {
        putJsonArray("user_ids") { ids.sorted().forEach { add(it) } }
        put("skip_if_already_edited", preserve)
    }
    val fields = preferenceField(key, value) + ("target_users" to targets.toString())
    form<JsonObject>("PATCH", "settings", fields).requireApplied()
}

private fun Api.preferenceField(key: Preference, value: Setting): Map<String, String> {
    val encoded = when (value) {
        is Setting.Theme -> value.code.toString()
        is Setting.UserList -> value.code.toString()
        is Setting.Playback -> value.key
        is Setting.FontSize -> value.px.toString()
        is Setting.LineSpacing -> value.percent.toString()
        is Setting.TimeZone -> value.id
        is Setting.Language -> value.code
        is Setting.EmojiSet -> value.key
        is Setting.EmailAudience -> value.code.toString()
        Setting.Home.Recent -> if (featureLevel in 1..453) "recent_topics" else "recent"
        Setting.Home.Inbox -> "inbox"
        Setting.Home.Combined -> "all_messages"
        is Setting.ChannelView -> value.code.toString()
        is Setting.TopicOrder -> value.code.toString()
        is Setting.ChannelCounts -> value.code.toString()
        is Setting.Read -> value.code.toString()
        is Setting.Toggle -> value.enabled.toString()
        is Setting.Sound -> value.name
        is Setting.Delay -> value.seconds.toString()
        is Setting.Policy -> if (key == Preference.ResolutionNotices) resolutionPolicies.entries.single { it.value == value }.key
            else (key.policies.indexOf(value) + 1).toString()
    }
    val property = if (featureLevel in 1..218) legacyNames[key] ?: key.property else key.property
    return mapOf(property to encoded)
}

internal suspend fun Api.patchSettings(fields: Map<String, String>) {
    val result = form<JsonObject>("PATCH", "settings", fields)
    if (!result["ignored_parameters_unsupported"]?.jsonArray.isNullOrEmpty()) throw ChatFailure(Problem.Server)
}
