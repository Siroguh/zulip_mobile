package chat.zurill.server

import chat.zurill.core.Change
import chat.zurill.core.CloudExpiryChanged
import chat.zurill.core.Announcement
import chat.zurill.core.MessageUpdate
import chat.zurill.core.OrganizationRule
import chat.zurill.core.AccountRules
import chat.zurill.core.AccountKind
import chat.zurill.core.combinedWith
import chat.zurill.core.BotPolicy
import chat.zurill.core.ChannelCreationPolicy
import chat.zurill.core.ConfiguredTopic
import chat.zurill.core.FolderLimits
import chat.zurill.core.GuestSetting
import chat.zurill.core.HistoryAccess
import chat.zurill.core.IdentityRule
import chat.zurill.core.PreviewSize
import chat.zurill.core.LEGACY_MESSAGE_LIMIT
import chat.zurill.core.MessagePolicy
import chat.zurill.core.DirectRules
import chat.zurill.core.DirectEntry
import chat.zurill.core.DeleteGroups
import chat.zurill.core.NotificationOptions
import chat.zurill.core.Preference
import chat.zurill.core.Setting
import chat.zurill.core.CollectionKind
import chat.zurill.core.ScheduleKind
import chat.zurill.core.ChatFailure
import chat.zurill.core.AlertAccess
import chat.zurill.core.AlertTarget
import chat.zurill.core.Problem
import chat.zurill.core.TopicVisibility
import chat.zurill.core.TopicRules
import chat.zurill.core.TopicMove
import chat.zurill.core.LinkUpdate
import chat.zurill.core.MoveRange
import chat.zurill.core.MoveGroups
import chat.zurill.core.MovePolicy
import chat.zurill.core.topicKey
import chat.zurill.core.Person
import chat.zurill.core.TypingTiming
import chat.zurill.core.PresenceConfig
import chat.zurill.core.PresencePage
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.util.concurrent.TimeUnit

internal class ExpiredQueue : Exception()

internal suspend fun Api.releaseQueue(id: String) = withContext(NonCancellable) {
    withTimeoutOrNull(3_000) {
        try {
            form<JsonObject>("DELETE", "events", mapOf("queue_id" to id))
        } catch (_: ChatFailure) {
            // The server expires abandoned queues when the connection is unavailable.
        } catch (_: ExpiredQueue) { /* already removed */ }
    }
}

@Serializable
private class Registration(
    val result: JsonElement? = null,
    @SerialName("queue_id") val queue: String,
    @SerialName("last_event_id") val cursor: Long,
    @SerialName("event_queue_longpoll_timeout_seconds") val timeout: Long = 90,
    @SerialName("user_topics") val topics: List<Policy> = emptyList(),
    @SerialName("unread_msgs") val unreads: JsonObject? = null,
    @SerialName("recent_private_conversations") val directHistory: JsonArray? = null,
    @SerialName("cross_realm_bots") val crossRealmBots: JsonArray? = null,
    @SerialName("starred_messages") val starred: MutableSet<Long>? = null,
    val reminders: JsonArray? = null,
    val subscriptions: List<Stream>? = null,
    @SerialName("user_settings") val settings: JsonObject? = null,
    @SerialName("server_can_summarize_topics") val canSummarize: Boolean = false,
    @SerialName("realm_can_summarize_topics_group") val summarize: JsonElement? = null,
    @SerialName("realm_enable_guest_user_indicator") val guestIndicator: JsonElement? = null,
    @SerialName("realm_enable_guest_user_dm_warning") val guestWarning: JsonElement? = null,
    @SerialName("realm_push_notifications_enabled") val push: Boolean = false,
    @SerialName("realm_digest_emails_enabled") val digest: Boolean = false,
    @SerialName("realm_message_content_allowed_in_email_notifications") val emailContent: Boolean = true,
    @SerialName("realm_plan_type") val plan: Int = 0,
    @SerialName("demo_organization_scheduled_deletion_date") val deadline: JsonElement? = null,
    @SerialName("realm_name") val realmName: JsonElement? = null,
    @SerialName("realm_url") val realmUrl: JsonElement? = null,
    @SerialName("realm_uri") val realmUri: JsonElement? = null,
    @SerialName("realm_uuid") val realmUuid: JsonElement? = null,
    @SerialName("realm_date_created") val realmCreated: JsonElement? = null,
    @SerialName("realm_message_retention_days") val retentionDays: Int? = 0,
    @SerialName("max_avatar_file_size_mib") val avatarLimit: Int? = null,
    @SerialName("max_file_upload_size_mib") val uploadLimit: Int? = null,
    @SerialName("server_thumbnail_formats") val thumbnailFormats: List<ThumbnailFormat> = emptyList(),
    @SerialName("realm_avatar_changes_disabled") val avatarRestricted: Boolean = false,
    @SerialName("server_avatar_changes_disabled") val avatarsLocked: Boolean = false,
    @SerialName("server_name_changes_disabled") val namesLocked: Boolean = false,
    @SerialName("realm_name_changes_disabled") val nameRestricted: Boolean? = null,
    @SerialName("realm_email_changes_disabled") val emailRestricted: Boolean? = null,
    @SerialName("realm_email_auth_enabled") val emailAuth: Boolean = false,
    @SerialName("realm_password_auth_enabled") val passwordLogin: Boolean? = null,
    @SerialName("password_min_length") val minimum: Int = 1,
    @SerialName("password_max_length") val maximum: Int? = null,
    @SerialName("zulip_version") val version: String? = null,
    @SerialName("zulip_feature_level") val level: Int = 0,
    @SerialName("max_topic_length") val topicLength: Int? = null,
    @SerialName("max_message_length") val messageLength: Int? = null,
    @SerialName("max_reminder_note_length") val noteLimit: Int? = null,
    @SerialName("realm_empty_topic_display_name") val emptyTopic: String? = null,
    @SerialName("realm_topics_policy") val topicPolicy: String? = null,
    @SerialName("realm_mandatory_topics") val mandatory: Boolean? = null,
    @SerialName("max_stream_name_length") val channelName: Int? = null,
    @SerialName("realm_new_stream_announcements_stream_id") val announcementChannel: JsonElement? = null,
    @SerialName("max_stream_description_length") val channelDescription: Int? = null,
    @SerialName("realm_can_create_public_channel_group") val publicChannels: JsonElement? = null,
    @SerialName("realm_can_create_private_channel_group") val privateChannels: JsonElement? = null,
    @SerialName("realm_can_create_web_public_channel_group") val webChannels: JsonElement? = null,
    @SerialName("realm_can_set_topics_policy_group") val channelTopics: JsonElement? = null,
    @SerialName("server_web_public_streams_enabled") val webEnabled: JsonElement? = null,
    @SerialName("realm_enable_spectator_access") val spectators: JsonElement? = null,
    @SerialName("realm_video_chat_provider") val callProvider: Int? = null,
    @SerialName("realm_jitsi_server_url") val jitsi: String? = null,
    @SerialName("server_jitsi_server_url") val defaultJitsi: String? = null,
    @SerialName("jitsi_server_url") val legacyJitsi: String? = null,
    @SerialName("has_zoom_token") val zoom: Boolean = false,
    @SerialName("has_webex_token") val webex: Boolean = false,
    @SerialName("has_google_meet_token") val google: Boolean = false,
    @SerialName("server_typing_started_wait_period_milliseconds") val repeatMs: Long = 10_000,
    @SerialName("server_typing_stopped_wait_period_milliseconds") val stopMs: Long = 5_000,
    @SerialName("server_typing_started_expiry_period_milliseconds") val expiryMs: Long = 15_000,
    @SerialName("user_status") val statuses: Map<Long, JsonObject>? = null,
    @SerialName("realm_presence_disabled") val disabled: Boolean = false,
    @SerialName("server_presence_ping_interval_seconds") val interval: Long = 60,
    @SerialName("server_presence_offline_threshold_seconds") val threshold: Long = 140,
    @SerialName("server_timestamp") val timestamp: Double? = null,
    @SerialName("presence_last_update_id") val presenceCursor: Long? = null,
    val presences: JsonObject? = null,
    @SerialName("muted_users") val muted: List<JsonObject>? = null,
    @SerialName("alert_words") val alerts: List<String>? = null,
    @SerialName("realm_emoji") val emoji: JsonObject? = null,
    @SerialName("realm_can_add_custom_emoji_group") val addEmoji: JsonElement? = null,
    @SerialName("realm_can_delete_any_message_group") val deleteAny: JsonElement? = null,
    @SerialName("realm_can_set_delete_message_policy_group") val setDeletePolicy: JsonElement? = null,
    @SerialName("realm_can_delete_own_message_group") val deleteOwn: JsonElement? = null,
    @SerialName("realm_can_mention_many_users_group") val broadcast: JsonElement? = null,
    @SerialName("realm_direct_message_permission_group") val direct: JsonElement? = null,
    @SerialName("realm_direct_message_initiator_group") val startDirect: JsonElement? = null,
    @SerialName("realm_private_message_policy") val legacyDirect: Int? = null,
    @SerialName("realm_wildcard_mention_policy") val legacyBroadcast: Int? = null,
    @SerialName("realm_delete_own_message_policy") val ownPolicy: Int? = null,
    @SerialName("realm_allow_message_deleting") val deleting: Boolean? = null,
    @SerialName("realm_allow_message_editing") val editing: Boolean? = null,
    @SerialName("realm_can_move_messages_between_topics_group") val moveWithin: JsonElement? = null,
    @SerialName("realm_can_move_messages_between_channels_group") val moveAcross: JsonElement? = null,
    @SerialName("realm_can_resolve_topics_group") val resolve: JsonElement? = null,
    @SerialName("realm_edit_topic_policy") val legacyWithin: Int? = null,
    @SerialName("realm_move_messages_between_streams_policy") val legacyAcross: Int? = null,
    @SerialName("realm_move_messages_within_stream_limit_seconds") val withinLimit: Long? = null,
    @SerialName("realm_move_messages_between_streams_limit_seconds") val acrossLimit: Long? = null,
    @SerialName("realm_message_content_edit_limit_seconds") val editLimit: Long? = null,
    @SerialName("realm_message_content_delete_limit_seconds") val deleteLimit: Long? = null,
    @SerialName("realm_message_edit_history_visibility_policy") val history: String? = null,
    @SerialName("realm_allow_edit_history") val legacyHistory: Boolean? = null,
    @SerialName("realm_enable_read_receipts") val receipts: Boolean? = null,
    @SerialName("realm_can_add_subscribers_group") val addSubscribers: JsonElement? = null,
    @SerialName("max_bulk_subscription_messages") val subscriptionLimit: Int? = null,
    @SerialName("max_bulk_new_subscription_messages") val legacySubscriptionLimit: Int? = null,
    @SerialName("realm_can_create_bots_group") val createBots: JsonElement? = null,
    @SerialName("realm_can_create_write_only_bots_group") val createIncoming: JsonElement? = null,
    @SerialName("realm_bot_creation_policy") val botCreation: Int? = null,
    @SerialName("realm_bot_domain") val botDomain: String? = null,
    @SerialName("realm_add_custom_emoji_policy") val emojiPolicy: Int? = null,
    @SerialName("realm_add_emoji_by_admins_only") val adminsOnly: Boolean? = null,
    @SerialName("navigation_views") val views: List<ViewWire>? = null,
    @SerialName("realm_linkifiers") val linkifiers: JsonElement? = null,
    @SerialName("realm_playgrounds") val playgrounds: JsonElement? = null,
    @SerialName("realm_default_external_accounts") val externalAccounts: JsonElement? = null,
    @SerialName("realm_default_code_block_language") val codeDefault: String? = null,
    @SerialName("realm_media_preview_size") val previewSize: JsonElement? = null,
    @SerialName("server_inline_image_preview") val serverImages: JsonElement? = null,
    @SerialName("realm_inline_image_preview") val realmImages: JsonElement? = null,
    @SerialName("tenor_api_key") val tenor: String? = null,
    @SerialName("klipy_api_key") val klipy: String? = null,
    @SerialName("giphy_api_key") val giphy: String? = null,
    @SerialName("realm_gif_rating_policy") val gifRating: JsonElement? = null,
    @SerialName("realm_giphy_rating") val legacyRating: JsonElement? = null,
    @SerialName("gif_rating_policy_options") val gifOptions: JsonElement? = null,
    @SerialName("gif_rating_options") val legacyOptions: JsonElement? = null,
    @SerialName("giphy_rating_options") val giphyOptions: JsonElement? = null,
    @SerialName("channel_folders") val folders: List<FolderWire>? = null,
    @SerialName("max_channel_folder_name_length") val folderName: Int = 60,
    @SerialName("max_channel_folder_description_length") val folderDescription: Int = 1024,
    @SerialName("realm_can_create_groups") val create: JsonElement? = null,
    @SerialName("realm_can_manage_all_groups") val manage: JsonElement? = null,
    @SerialName("realm_$WAITING_PERIOD") val waitingPeriod: JsonElement? = null,
    @SerialName("server_supported_permission_settings") val options: JsonElement? = null,
    @SerialName("realm_moderation_request_channel_id") val moderation: Long? = null,
    @SerialName("server_report_message_types") val reportTypes: List<ReportType>? = null,
)

@Serializable internal data class ReportType(val key: String, val name: String)

private fun Registration.reporting(channel: Long): Change.Moderation {
    val types = when {
        channel <= 0 || level < 382 -> emptyMap()
        level < 435 -> listOf("harassment", "inappropriate", "norms", "spam", "other").associateWith { "" }
        else -> reportTypes.orEmpty().associate { it.key to it.name }
    }
    return Change.Moderation(types)
}

private fun JsonObject.moderationChannel(): Long? {
    if (string("type") != "realm") return null
    val name = "moderation_request_channel_id"
    return when (string("op")) {
        "update_dict" -> (get("data") as? JsonObject)?.number(name)
        "update" -> number("value").takeIf { string("property") == name }
        else -> null
    }
}

@Serializable private data class Policy(
    @SerialName("stream_id") val channel: Long,
    @SerialName("topic_name") val topic: String,
    @SerialName("visibility_policy") val value: Int,
    @SerialName("last_updated") val updated: Long? = null,
)

private fun List<Policy>.visibility() = mapNotNull { row ->
    val policy = when (row.value) {
        0 -> TopicVisibility.Default
        1 -> TopicVisibility.Muted
        2 -> TopicVisibility.Unmuted
        3 -> TopicVisibility.Followed
        else -> return@mapNotNull null
    }
    ConfiguredTopic(row.channel, row.topic, policy, row.updated?.takeIf { it in 1..253402300799L })
}

@Serializable private data class Events(val events: List<JsonObject>)

// Keep only the public identity, never service configuration or credentials from realm_bot.
private fun MutableMap<Long, AccountKind>.identity(user: JsonObject, bot: Boolean, removed: Boolean = false) {
    fun field(key: String) = (user[key] as? JsonPrimitive)?.takeUnless { it.isString }
    val id = field("user_id")?.longOrNull?.takeIf { it > 0 } ?: return
    if (removed || field("is_deleted")?.booleanOrNull == true) {
        remove(id)
        return
    }
    val kind = displayKind(id, field("is_bot")?.booleanOrNull, field("bot_type")?.intOrNull,
        field("bot_owner_id")?.longOrNull, bot || field("is_system_bot")?.booleanOrNull == true ||
            field("is_cross_realm_bot")?.booleanOrNull == true, user.string("date_joined").orEmpty()) ?: return
    this[id] = get(id).combinedWith(kind) ?: return
}

private fun List<JsonObject>.accountKinds() = buildMap<Long, AccountKind> {
    for (event in this@accountKinds) {
        val bot = when (event.string("type")) {
            "realm_user" -> false
            "realm_bot" -> true
            else -> continue
        }
        val user = event[if (bot) "bot" else "person"] as? JsonObject ?: continue
        when (event.string("op")) {
            "add", "update" -> identity(user, bot)
            "remove", "delete" -> identity(user, bot, removed = true)
        }
    }
}

// Visibility changes can replace the API alias in a separate event for the same person.
// Keep the usual directory invalidation for mixed batches, including role or access changes.
private fun List<JsonObject>.otherPeopleChanges(updated: Set<Long>) = any { event ->
    when (event.string("type")) {
        "realm_bot", "custom_profile_fields" -> true
        "realm_user" -> {
            val user = event["person"] as? JsonObject ?: return@any true
            val id = user.number("user_id") ?: return@any true
            event.string("op") != "update" || id !in updated ||
                user.keys.any { it != "user_id" && it != "email" && it != "delivery_email" }
        }
        else -> false
    }
}

internal fun JsonObject.urlEmbed(): Change.UrlEmbed? {
    if (string("type") != "url_embed_data") return null
    fun text(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
    return Change.UrlEmbed(text("content") ?: return null, text("rendered_content") ?: return null)
}

private val interests = mapOf(
    "message" to Change.NewMessage,
    "update_message" to Change.History,
    "delete_message" to Change.History,
    "update_message_flags" to Change.History,
    "reaction" to Change.History,
    "submessage" to Change.History,
    "subscription" to Change.Channels,
    "stream" to Change.Channels,
    "default_streams" to Change.DefaultChannels,
    "realm_user_settings_defaults" to Change.UserDefaults,
    "realm_export_consent" to Change.ExportConsents,
    "realm_export" to Change.Exports,
    "realm_domains" to Change.Joining,
    "device" to Change.PushDevices,
    "invites_changed" to Change.Invitations,
    "realm_user" to Change.People,
    "custom_profile_fields" to Change.People,
    "user_group" to Change.Groups,
    "navigation_view" to Change.Views(),
    "channel_folder" to Change.Folders(),
    "drafts" to Change.Saved(CollectionKind.Drafts),
    "saved_snippets" to Change.Saved(CollectionKind.Snippets),
    "scheduled_messages" to Change.Pending(ScheduleKind.Messages),
    "reminders" to Change.Pending(ScheduleKind.Reminders),
    "attachment" to Change.Uploads,
)

internal fun JsonArray.directHistory(me: Long) = Change.DirectHistory(mapNotNull { item ->
    val row = item as? JsonObject ?: return@mapNotNull null
    val latest = row.number("max_message_id")?.takeIf { it > 0 } ?: return@mapNotNull null
    val ids = row["user_ids"] as? JsonArray ?: return@mapNotNull null
    val others = mutableSetOf<Long>()
    for (user in ids) {
        val id = (user as? JsonPrimitive)?.longOrNull ?: return@mapNotNull null
        if (id <= 0 || id == me || !others.add(id)) return@mapNotNull null
    }
    DirectEntry(latest, others)
})

private suspend fun Api.register() = form<Registration>("POST", "register", mapOf(
    "event_types" to json.encodeToString(interests.keys.toList() + callEvents + listOf("realm", "realm_bot", "realm_emoji", "realm_linkifiers", "realm_playgrounds", "user_topic", "user_settings", "typing", "typing_edit_message", "presence", "user_status", "muted_users", "alert_words", "url_embed_data")),
    "fetch_event_types" to json.encodeToString(listOf("message", "update_message_flags", "starred_messages", "recent_private_conversations", "realm", "realm_emoji", "realm_linkifiers", "realm_playgrounds", "video_calls", "user_topic", "subscription", "user_settings", "presence", "user_status", "muted_users", "alert_words", "navigation_views", "channel_folders", "reminders", "tenor", "klipy", "giphy")),
    "include_subscribers" to "false",
    "slim_presence" to "true",
    "client_capabilities" to """{"empty_topic_name":true,"bulk_message_deletion":true,"stream_typing_notifications":true,"user_settings_object":true,"simplified_presence_events":true,"individual_emoji_changes":true,"linkifier_url_template":true,"notification_settings_null":true}""",
    "apply_markdown" to "true",
))

private fun historyAccess(mode: String?, legacy: Boolean?) = when (mode) {
    "all" -> HistoryAccess.All
    "moves" -> HistoryAccess.Moves
    null -> if (legacy == true) HistoryAccess.All else HistoryAccess.None
    else -> HistoryAccess.None
}

private fun Registration.messagePolicy() = MessagePolicy(level, editing == true,
    editLimit?.takeIf { it > 0 }, deleteLimit?.takeIf { it > 0 }, historyAccess(history, legacyHistory.takeIf { level < 358 }),
    level >= 137 && receipts == true, DeleteGroups(deleteAny?.permission(), deleteOwn?.permission()),
    ownPolicy ?: deleting?.let { if (it) 5 else 2 }, timestamp?.let { it.toLong() - System.currentTimeMillis() / 1000 } ?: 0,
    MovePolicy(MoveGroups(moveWithin?.permission(), moveAcross?.permission(), resolve?.permission()),
        legacyWithin, legacyAcross, withinLimit, acrossLimit),
    broadcast = broadcast?.permission().takeIf { level >= 352 }, legacyBroadcast = legacyBroadcast.takeIf { level < 352 },
    direct = when {
        level < 270 -> legacyDirect?.let { DirectRules(legacy = it) }
        direct != null || startDirect != null -> DirectRules(direct.grant(), startDirect.grant())
        else -> null
    })

private fun MessagePolicy.updated(setting: (String) -> JsonElement?): MessagePolicy {
    fun flag(name: String) = (setting(name) as? JsonPrimitive)?.booleanOrNull
    fun limit(name: String, previous: Long?): Long? {
        val value = setting(name) ?: return previous
        if (value == JsonNull) return null
        val seconds = (value as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return previous
        if (seconds == 0L && (name == "message_content_edit_limit_seconds" && level < 138 ||
                name == "message_content_delete_limit_seconds" && level < 100)) return null
        return seconds.takeIf { it > 0 } ?: previous
    }
    val visibility = if (level >= 358) setting("message_edit_history_visibility_policy")?.let {
        historyAccess((it as? JsonPrimitive)?.contentOrNull, null)
    } else setting("allow_edit_history")?.let { historyAccess(null, it == JsonPrimitive(true)) }
    val authorize = setting("direct_message_permission_group")
    val initiate = setting("direct_message_initiator_group")
    val privatePolicy = setting("private_message_policy")
    return copy(editing = flag("allow_message_editing") ?: editing,
        direct = when {
            level < 270 && privatePolicy != null -> DirectRules(legacy = (privatePolicy as? JsonPrimitive)?.intOrNull)
            level >= 270 && (authorize != null || initiate != null) -> DirectRules(
                if (authorize == null) direct?.authorize else authorize.grant(),
                if (initiate == null) direct?.start else initiate.grant())
            else -> direct
        },
        broadcast = if (level >= 352) setting("can_mention_many_users_group")?.permission() ?: broadcast else null,
        legacyBroadcast = if (level < 352) (setting("wildcard_mention_policy") as? JsonPrimitive)?.intOrNull ?: legacyBroadcast else null,
        editLimit = limit("message_content_edit_limit_seconds", editLimit),
        deleteLimit = limit("message_content_delete_limit_seconds", deleteLimit),
        move = MovePolicy(MoveGroups(setting("can_move_messages_between_topics_group")?.permission() ?: move.groups.within,
            setting("can_move_messages_between_channels_group")?.permission() ?: move.groups.across,
            setting("can_resolve_topics_group")?.permission() ?: move.groups.resolve),
            (setting("edit_topic_policy") as? JsonPrimitive)?.intOrNull ?: move.legacyWithin,
            (setting("move_messages_between_streams_policy") as? JsonPrimitive)?.intOrNull ?: move.legacyAcross,
            limit("move_messages_within_stream_limit_seconds", move.withinLimit),
            limit("move_messages_between_streams_limit_seconds", move.acrossLimit)),
        history = visibility ?: history,
        receipts = level >= 137 && (flag("enable_read_receipts") ?: receipts),
        delete = DeleteGroups(setting("can_delete_any_message_group")?.permission() ?: delete.any,
            setting("can_delete_own_message_group")?.permission() ?: delete.own),
        legacyOwn = (setting("delete_own_message_policy") as? JsonPrimitive)?.intOrNull
            ?: flag("allow_message_deleting")?.let { if (it) 5 else 2 } ?: legacyOwn)
}

private fun Registration.topicRules(): TopicRules {
    val empty = when {
        level < 334 -> false
        level < 392 -> mandatory == false
        else -> topicPolicy == "allow_empty_topic"
    }
    return TopicRules(emptyTopic?.takeIf { level >= 334 && it.isNotBlank() }, empty,
        topicLength?.takeIf { it > 0 } ?: 60, noTopicAlias = level >= 370,
        summarize = if (level >= 350 && canSummarize) summarize.grant() else null)
}

/** A notification can outlive every foreground queue. Fetch only the permissions
 * needed for this action and release the temporary registration before writing. */
internal suspend fun Api.alertAccess(target: AlertTarget, reply: Boolean): AlertAccess {
    val types = if (reply && target.participants == null) """["realm","muted_users","subscription"]"""
        else """["realm","muted_users"]"""
    val data = post("register", mapOf("event_types" to types, "fetch_event_types" to types, "include_subscribers" to "false",
        "client_capabilities" to """{"empty_topic_name":true,"notification_settings_null":true}"""))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        data.requireApplied()
        val snapshot = json.decodeFromJsonElement(Registration.serializer(), data)
        if (snapshot.level < 366) throw ChatFailure(Problem.Forbidden)
        featureLevel = snapshot.level
        val muted = snapshot.muted?.mapTo(mutableSetOf()) { user ->
            (user["id"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
                ?: throw ChatFailure(Problem.Server)
        } ?: throw ChatFailure(Problem.Server)
        messageLimit = snapshot.messageLength?.takeIf { it > 0 } ?: 0
        val direct = snapshot.messagePolicy().direct?.takeIf { it.authorize != null && it.start != null }
        val joined = snapshot.subscriptions.orEmpty().filter { !it.archived && it.post.grant() != null }.map(Stream::subscription)
        return AlertAccess(muted, messageLimit, direct, snapshot.topicRules(), joined)
    } finally { releaseQueue(queue) }
}

private fun JsonObject.linkUpdates(): List<LinkUpdate> = when (string("type")) {
    "delete_message" -> listOf(LinkUpdate(ids("message_ids").ifEmpty { listOfNotNull(number("message_id")) }, deleted = true))
    "update_message" -> {
        val edited = number("message_id")
        val moved = "new_stream_id" in this || "subject" in this
        listOf(LinkUpdate(ids("message_ids").ifEmpty { listOfNotNull(edited) },
            channel = if (moved) number("new_stream_id") ?: number("stream_id") else null,
            topic = if (moved) string("subject") ?: string("orig_subject") else null,
            edited = edited?.takeIf { !moved || "rendered_content" in this || "content" in this }))
    }
    "update_message_flags" -> if (string("flag") == "collapsed" && string("op") == "add")
        ids("messages").map { LinkUpdate(listOf(it), edited = it) } else emptyList()
    else -> emptyList()
}

private fun JsonObject.topicMove(): TopicMove? {
    if (string("type") != "update_message") return null
    val range = when (string("propagate_mode")) {
        "change_all" -> MoveRange.EntireTopic
        "change_later" -> MoveRange.FromHere
        else -> return null
    }
    val old = number("stream_id")?.takeIf { it > 0 } ?: return null
    val original = string("orig_subject") ?: return null
    val channel = if ("new_stream_id" in this) number("new_stream_id")?.takeIf { it > 0 } ?: return null else old
    val topic = if ("subject" in this) string("subject") ?: return null else original
    val anchor = number("message_id")?.takeIf { it > 0 } ?: return null
    return TopicMove(topicKey(old, original), channel, topic, anchor, range).takeIf { it.from != it.to }
}

/** Each foreground collector owns a queue. Only acknowledge events after handing them off. */
internal fun Api.eventChanges(me: Person) = flow {
    var backoff = 1_000L
    while (currentCoroutineContext().isActive) {
        var registration: Registration? = null
        var expired = false
        try {
            val signedIn = this@eventChanges.account
            val started = System.nanoTime() / 1_000_000
            val queue = register()
            featureLevel = queue.level
            pendingThumbnailFormat.value = if (queue.level >= 479) queue.thumbnailFormats.preferredStill() else null
            animatedThumbnailFormat.value = if (queue.level >= 273) queue.thumbnailFormats.preferredAnimation() else null
            reminderNoteLimit = queue.noteLimit
            messageLimit = queue.messageLength?.takeIf { it > 0 } ?: LEGACY_MESSAGE_LIMIT
            uploadLimitMiB = queue.uploadLimit?.coerceAtLeast(0)
            registration = queue
            echoQueue.value = queue.queue
            val timeout = queue.timeout.coerceIn(1, 2_147_483)
            // Only GET events uses this client. Reuse the same cursor on a stale pooled
            // connection instead of discarding the queue and its pending delivery receipts.
            val poller = http.newBuilder().retryOnConnectionFailure(true).callTimeout(timeout, TimeUnit.SECONDS)
                .readTimeout(timeout, TimeUnit.SECONDS).build()
            var cursor = queue.cursor
            val unreads = queue.unreads?.let { withContext(Dispatchers.Default) { UnreadIndex(me, it) } }
            val initialUnreads = unreads?.let { withContext(Dispatchers.Default) { it.snapshot() } }
            val stars = queue.starred
            var emoji = queue.emoji?.customEmoji().orEmpty()
            val statuses = queue.statuses.orEmpty().mapValuesTo(mutableMapOf()) { it.value.userStatus() }
            val options = (queue.options as? JsonObject)?.takeIf { queue.level >= 326 }
            val rules = options?.groupRules().orEmpty()
            val channelRules = options?.channelRules().orEmpty().filterKeys { queue.level >= it.level }
            var groupSettings = Change.GroupSettings(queue.create?.permission(), queue.manage?.permission(), rules,
                channelRules, queue.setDeletePolicy?.permission(), queue.waitingPeriod.waitingDays())
            var topicRules = queue.topicRules()
            val guestSettings = mutableMapOf<GuestSetting, Boolean>()
            fun guestSetting(setting: GuestSetting, value: JsonElement?) {
                if (queue.level < setting.level || value == null) return
                val flag = value.guestFlag()
                if (flag == null) guestSettings.remove(setting) else guestSettings[setting] = flag
            }
            guestSetting(GuestSetting.Indicator, queue.guestIndicator)
            guestSetting(GuestSetting.DirectWarning, queue.guestWarning)
            var messagePolicy = queue.messagePolicy()
            var plan = queue.plan
            var days = queue.retentionDays ?: -1
            fun retentionPolicy() = retentionPolicy(days, plan, queue.level)
            var creation = if (queue.level >= 417 && queue.channelName != null && queue.channelDescription != null)
                ChannelCreationPolicy(queue.publicChannels?.permission(), queue.privateChannels?.permission(),
                    queue.webChannels?.permission(), queue.channelTopics?.permission(),
                    queue.webEnabled == JsonPrimitive(true) && plan in webPublicPlans, queue.spectators == JsonPrimitive(true),
                    queue.channelName, queue.channelDescription, queue.announcementChannel.destinationId()?.takeIf { it > 0 }) else null
            var userPolicy = Change.UserPolicy(queue.level, queue.deleteAny?.permission(),
                BotPolicy(queue.createBots?.permission(), queue.createIncoming?.permission(), queue.botCreation.takeIf { queue.level < 344 }, queue.botDomain),
                queue.addSubscribers?.permission(), when {
                    queue.level >= 515 -> queue.subscriptionLimit
                    queue.level >= 397 -> queue.legacySubscriptionLimit
                    else -> null
                }?.takeIf { it >= 0 })
            var notifications = NotificationOptions(queue.settings?.sounds().orEmpty(), queue.push, queue.digest, queue.plan in 2..4, queue.emailContent)
            var avatar = queue.avatarLimit?.let { Change.AvatarSettings(it, queue.avatarRestricted || queue.avatarsLocked) }
            var account = AccountRules(if (queue.namesLocked) true else queue.nameRestricted, queue.emailRestricted,
                queue.emailAuth, queue.minimum, queue.maximum, queue.version, queue.level, queue.passwordLogin)
            val calls = CallSettings(queue.level, queue.callProvider, queue.jitsi, queue.defaultJitsi ?: queue.legacyJitsi,
                queue.zoom, queue.webex, queue.google)
            val gifOptions = when {
                queue.level >= 453 -> queue.gifOptions
                queue.level >= 442 -> queue.legacyOptions
                else -> queue.giphyOptions
            }
            fun gifs(value: JsonElement?) = gifSource(queue.level, gifPolicy(value, gifOptions)?.current,
                queue.tenor, queue.klipy, queue.giphy)
            var size = queue.previewSize.previewSize(queue.level)
            var images = queue.realmImages
            fun previews() = Change.Previews(queue.serverImages != JsonPrimitive(false) && images != JsonPrimitive(false),
                size ?: PreviewSize.Normal)
            emit(buildSet {
                add(Change.Registered)
                queue.crossRealmBots?.let { rows ->
                    val kinds = buildMap<Long, AccountKind> {
                        for (row in rows) if (row is JsonObject) identity(row, bot = true)
                    }
                    if (kinds.isNotEmpty()) add(Change.AccountKinds(kinds))
                }
                if (queue.deadline != null && queue.result == JsonPrimitive("success") && signedIn === this@eventChanges.account) {
                    cloudExpiry(signedIn, origin, me.id, started, queue.level, queue.plan, queue.timestamp,
                        queue.deadline, queue.realmName, queue.realmUrl, queue.realmUri, queue.realmUuid, queue.realmCreated)?.let(::add)
                }
                queue.directHistory?.let { add(it.directHistory(me.id)) }
                if (size != null || images != null || queue.serverImages != null) add(previews())
                gifs(if (queue.level >= 453) queue.gifRating else queue.legacyRating)?.let { add(Change.Gifs(it)) }
                uploadLimitMiB?.let { add(Change.UploadLimit(it)) }
                if (queue.level >= 399) queue.reminders?.let { add(Change.Reminders(it.reminderMarks())) }
                if (initialUnreads != null) add(initialUnreads)
                if (stars != null) add(Change.StarCount(stars.size))
                if (queue.editing != null || queue.history != null || queue.legacyHistory != null || queue.receipts != null ||
                    queue.deleteAny != null || queue.deleteOwn != null || messagePolicy.legacyOwn != null ||
                    messagePolicy.direct != null || messagePolicy.broadcast != null || messagePolicy.legacyBroadcast != null ||
                    messagePolicy.move != MovePolicy()) add(Change.MessageRules(messagePolicy))
                if (queue.topicLength != null || queue.emptyTopic != null || queue.topicPolicy != null || queue.mandatory != null || topicRules.summarize != null)
                    add(Change.Topics(topicRules))
                creation?.let { add(Change.ChannelCreation(it)) }
                retentionPolicy()?.let { add(Change.Retention(it)) }
                if (queue.level > 0) add(userPolicy)
                if (guestSettings.isNotEmpty()) add(Change.Guests(queue.level, guestSettings.toMap()))
                if (account.nameRestricted != null || account.emailRestricted != null || account.password || account.passwordLogin != null || account.version != null)
                    add(Change.AccountPolicy(account))
                calls.options()?.let { add(Change.Calls(it)) }
                if (queue.level >= 510) add(Change.CanHideLinkPreviews)
                avatar?.let { add(it) }
                if (queue.create != null || queue.manage != null || rules.isNotEmpty() || channelRules.isNotEmpty() ||
                    groupSettings.waitingDays != null) add(groupSettings)
                queue.moderation?.let { add(queue.reporting(it)) }
                queue.alerts?.let { add(Change.Alerts(it)) }
                if (queue.emoji != null) add(Change.EmojiList(emoji))
                emojiPolicy(queue.addEmoji, queue.emojiPolicy, queue.adminsOnly)?.let { add(it) }
                queue.views?.let { add(Change.Views(it.map(ViewWire::view))) }
                if (queue.level >= 176) queue.linkifiers?.let { add(it.linkifierChange()) }
                if (queue.level >= 196) queue.playgrounds?.let { add(Change.Playgrounds(it.playgroundList().orEmpty())) }
                queue.externalAccounts?.let { add(it.externalAccountPatterns()) }
                queue.codeDefault?.let { add(Change.CodeDefault(it)) }
                queue.folders?.let { add(Change.Folders(it.ordered(), FolderLimits(queue.folderName, queue.folderDescription, queue.level >= 414))) }
                queue.muted?.let { add(Change.MutedUsers(it.mapNotNull { user -> user.number("id") }.toSet())) }
                if (queue.statuses != null) add(Change.Statuses(statuses.toMap()))
                if (!queue.disabled && queue.presences != null && queue.timestamp != null && queue.presenceCursor != null) {
                    val page = PresencePage(queue.presences.lastSeen(), queue.timestamp.toLong(), queue.presenceCursor)
                    add(Change.PresenceStart(PresenceConfig(page, queue.interval, queue.threshold)))
                }
                queue.settings?.let { add(Change.PrivacySettings(it.privacy(), TypingTiming(queue.repeatMs.coerceAtLeast(250),
                    queue.stopMs.coerceAtLeast(250), queue.expiryMs.coerceAtLeast(250), queue.level >= 361))) }
                if (queue.settings != null || queue.noteLimit != null || queue.messageLength != null)
                    add(Change.Preferences(queue.settings?.preferences(queue.canSummarize).orEmpty(), notifications, queue.level, queue.noteLimit,
                        messageLimit, queue.settings?.emojiChoices().orEmpty()))
                if (queue.topics.isNotEmpty()) add(Change.Visibility(queue.topics.visibility()))
                queue.subscriptions?.let { add(Change.Subscriptions(it.filterNot(Stream::archived).map(Stream::subscription))) }
            })
            while (currentCoroutineContext().isActive) {
                val batch = get<Events>("events", mapOf(
                    "queue_id" to queue.queue, "last_event_id" to cursor.toString(),
                ), poller).events.filter { (it.number("id") ?: throw ChatFailure(Problem.Server)) > cursor }
                backoff = 1_000L
                val changes = batch.mapNotNull { interests[it.string("type")] }.toMutableSet<Change>()
                val kinds = batch.accountKinds()
                if (kinds.isNotEmpty()) changes.add(Change.AccountKinds(kinds))
                if (queue.level >= 513) batch.mapNotNullTo(changes) { it.urlEmbed() }
                if (Change.History in changes || Change.NewMessage in changes) {
                    val updates = batch.messageUpdates(me)
                    if (updates != null) changes.add(updates)
                    else {
                        val reads = mutableListOf<MessageUpdate.Flags>()
                        for (item in batch) when (item.string("type")) {
                            "message" -> if (item.string("local_message_id") != null) {
                                val arrival = listOf(item).messageUpdates(me)?.items?.singleOrNull() as? MessageUpdate.New
                                if (arrival?.localId != null) changes.add(Change.Delivered(arrival))
                            }
                            "update_message_flags" -> if (item.string("flag") == "read") {
                                val flag = listOf(item).messageUpdates(me)?.items?.singleOrNull() as? MessageUpdate.Flags
                                if (flag != null) reads.add(flag)
                            }
                        }
                        if (reads.isNotEmpty()) changes.add(Change.ReadFlags(reads))
                    }
                }
                if (batch.any { it.string("type") == "custom_profile_fields" }) changes.add(Change.ProfileFields)
                if (queue.level >= 399 && Change.Pending(ScheduleKind.Reminders) in changes) batch.reminderChanges()?.let(changes::add)
                val moves = batch.mapNotNull { it.topicMove() }
                if (moves.isNotEmpty()) changes.add(Change.TopicMoves(moves))
                val links = batch.flatMap { it.linkUpdates() }
                if (links.isNotEmpty()) changes.add(Change.MessageLinks(links))
                if (unreads != null && (Change.History in changes || Change.NewMessage in changes)) {
                    withContext(Dispatchers.Default) { unreads.apply(batch) }?.let(changes::add)
                }
                if (stars != null && (Change.History in changes || Change.NewMessage in changes)) {
                    withContext(Dispatchers.Default) { stars.updateStars(batch) }?.let(changes::add)
                }
                if (queue.level >= 176) batch.lastOrNull { it.string("type") == "realm_linkifiers" }?.let {
                    changes.add(it["realm_linkifiers"].linkifierChange())
                }
                if (queue.level >= 196) batch.lastOrNull { it.string("type") == "realm_playgrounds" }?.let {
                    changes.add(Change.Playgrounds(it["realm_playgrounds"].playgroundList().orEmpty()))
                }
                for (event in batch) if (event.string("type") == "realm_bot") {
                    val bot = event["bot"] as? JsonObject ?: continue
                    // The previous owner can lose management access via a bot-only
                    // delete. Rotation also invalidates a key already on screen.
                    if (event.string("op") != "update" || bot.keys.any { it != "user_id" && it != "services" })
                        changes.add(Change.People)
                    if ("services" in bot) bot.number("user_id")?.let { changes.add(Change.BotService(it)) }
                }
                val people = batch.mapNotNull { event ->
                    if (event.string("type") != "realm_user" || event.string("op") != "update") return@mapNotNull null
                    event["person"] as? JsonObject
                }
                val own = people.filter { it.number("user_id") == me.id }
                if (me.id in kinds || own.any { "full_name" in it || "delivery_email" in it || "role" in it || "is_active" in it || "is_billing_admin" in it }) {
                    changes.add(Change.AccountChanged)
                    own.asReversed().firstNotNullOfOrNull { it.string("full_name") }?.let { changes.add(Change.OwnName(it)) }
                }
                val emails = people.mapNotNull { user ->
                    if ("delivery_email" !in user) return@mapNotNull null
                    val id = user.number("user_id") ?: return@mapNotNull null
                    id to (user["delivery_email"] as? JsonPrimitive)?.takeIf { it.isString && it.content.isNotBlank() }?.content
                }.toMap()
                if (emails.isNotEmpty()) changes.add(Change.DeliveryEmails(emails, batch.otherPeopleChanges(emails.keys)))
                val before = groupSettings
                val previousUserPolicy = userPolicy
                val previousCreation = creation
                val previousRetention = retentionPolicy()
                val previousTopics = topicRules
                val previousGuests = guestSettings.toMap()
                val previousMessages = messagePolicy
                val previousOptions = notifications
                val previousAvatar = avatar
                val previousAccount = account
                val previousCalls = calls.options()
                var newPolicy: Change.EmojiPolicy? = null
                var codeDefault: String? = null
                var gifRating: JsonElement? = null
                var previewsChanged = false
                for (event in batch) {
                    calls.token(event)
                    if (event.string("type") != "realm") continue
                    fun setting(name: String) = when (event.string("op")) {
                        "update" -> event["value"].takeIf { event.string("property") == name }
                        "update_dict" -> (event["data"] as? JsonObject)?.get(name)
                        else -> null
                    }
                    messagePolicy = messagePolicy.updated(::setting)
                    if (queue.deadline != null && (setting("demo_organization_scheduled_deletion_date") != null ||
                        setting("url") != null || setting("uri") != null || setting("string_id") != null))
                        changes.add(CloudExpiryChanged)
                    for (key in GuestSetting.entries) guestSetting(key, setting(key.field))
                    if (setting("name") != null || setting("description") != null || setting("org_type") != null || setting(DIRECTORY_CONSENT) != null ||
                        setting("plan_type") != null || setting("icon_source") != null || setting("logo_source") != null || setting("night_logo_source") != null ||
                        setting("icon_url") != null || setting("logo_url") != null || setting("night_logo_url") != null)
                        changes.add(Change.OrganizationProfileChanged)
                    if (IdentityRule.entries.any { setting(it.property) != null }) changes.add(Change.IdentityRules)
                    if (setting(CHANNEL_EVENTS) != null || Announcement.entries.any { setting(it.property) != null })
                        changes.add(Change.AutomatedNoticesChanged)
                    setting(WAITING_PERIOD)?.let {
                        groupSettings = groupSettings.copy(waitingDays = it.waitingDays())
                        changes.add(Change.OrganizationPermissions)
                        changes.add(Change.Groups)
                    }
                    if (setting("plan_type") != null || setting("workplace_users_group") != null || setting(SPECTATOR_ACCESS) != null ||
                        setting("create_public_stream_policy") != null || setting("create_private_stream_policy") != null ||
                        setting("create_web_public_stream_policy") != null ||
                        OrganizationRule.entries.any { setting(it.field) != null }) changes.add(Change.OrganizationPermissions)
                    if (setting("video_chat_provider") != null || setting("jitsi_server_url") != null) changes.add(Change.CallSettingsChanged)
                    (setting("video_chat_provider") as? JsonPrimitive)?.let { calls.provider = it.intOrNull }
                    setting("message_retention_days")?.let { days = (it as? JsonPrimitive)?.intOrNull ?: 0 }
                    if (setting("send_welcome_emails") != null || setting("welcome_message_custom_text") != null) changes.add(Change.Onboarding)
                    if (setting("default_language") != null || setting("default_code_block_language") != null ||
                        setting("default_avatar_source") != null || setting(DIGESTS) != null || setting(DIGEST_DAY) != null ||
                        setting(EMAIL_CONTENT) != null || setting(ENCRYPTED_PUSH) != null) changes.add(Change.UserDefaults)
                    setting(gifField(queue.level))?.let { gifRating = it }
                    setting("inline_image_preview")?.let { images = it; previewsChanged = true }
                    if (setting("inline_url_embed_preview") != null) previewsChanged = true
                    if (queue.level >= 469) setting("media_preview_size")?.let {
                        size = it.previewSize(queue.level)
                        previewsChanged = true
                    }
                    if (setting("invite_required") != null || setting("emails_restricted_to_domains") != null ||
                        setting("disallow_disposable_email_addresses") != null) changes.add(Change.Joining)
                    setting("default_code_block_language")?.let { value ->
                        codeDefault = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                    }
                    setting("plan_type")?.let { plan = (it as? JsonPrimitive)?.intOrNull ?: 0 }
                    if (queue.level >= 350 && queue.canSummarize) setting(OrganizationRule.Summarize.field)?.let {
                        topicRules = topicRules.copy(summarize = it.grant())
                    }
                    if (queue.level >= 392) {
                        (setting("topics_policy") as? JsonPrimitive)?.let {
                            topicRules = topicRules.copy(allowEmpty = it.content == "allow_empty_topic")
                            changes.add(Change.Channels)
                        }
                    } else if (queue.level >= 334) {
                        (setting("mandatory_topics") as? JsonPrimitive)?.booleanOrNull?.let {
                            topicRules = topicRules.copy(allowEmpty = !it)
                            changes.add(Change.Channels)
                        }
                    }
                    setting("can_delete_any_message_group")?.let { userPolicy = userPolicy.copy(deleteMessages = it.permission()) }
                    if (setting("create_multiuse_invite_group") != null || setting("can_invite_users_group") != null ||
                        setting("invite_to_realm_policy") != null) changes.add(Change.InvitePermissions)
                    setting("can_add_subscribers_group")?.let { userPolicy = userPolicy.copy(addSubscribers = it.permission()) }
                    val bots = userPolicy.bots
                    userPolicy = userPolicy.copy(bots = if (queue.level < 344) bots.copy(
                        legacy = (setting("bot_creation_policy") as? JsonPrimitive)?.intOrNull ?: bots.legacy)
                    else bots.copy(create = setting("can_create_bots_group")?.permission() ?: bots.create,
                        incoming = setting("can_create_write_only_bots_group")?.permission() ?: bots.incoming))
                    (setting("jitsi_server_url") as? JsonPrimitive)?.let { calls.custom = it.contentOrNull }
                    groupSettings = groupSettings.copy(create = setting("can_create_groups")?.permission() ?: groupSettings.create,
                        manage = setting("can_manage_all_groups")?.permission() ?: groupSettings.manage,
                        setDeletePolicy = setting("can_set_delete_message_policy_group")?.permission() ?: groupSettings.setDeletePolicy)
                    fun flag(name: String) = (setting(name) as? JsonPrimitive)?.booleanOrNull
                    creation = creation?.let { policy -> policy.copy(
                        announcementChannel = (setting(Announcement.Channels.property)?.let { it.destinationId() ?: -1L }
                            ?: policy.announcementChannel)?.takeIf { it > 0 },
                        public = setting("can_create_public_channel_group")?.permission() ?: policy.public,
                        privateGroup = setting("can_create_private_channel_group")?.permission() ?: policy.privateGroup,
                        web = setting("can_create_web_public_channel_group")?.permission() ?: policy.web,
                        topics = setting("can_set_topics_policy_group")?.permission() ?: policy.topics,
                        webEnabled = queue.webEnabled == JsonPrimitive(true) && plan in webPublicPlans,
                        spectators = setting(SPECTATOR_ACCESS)?.let { it == JsonPrimitive(true) } ?: policy.spectators,
                    ) }
                    emojiPolicy(setting("can_add_custom_emoji_group"), (setting("add_custom_emoji_policy") as? JsonPrimitive)?.intOrNull,
                        flag("add_emoji_by_admins_only"))?.let { newPolicy = it }
                    flag("avatar_changes_disabled")?.let { avatar = avatar?.copy(restricted = it || queue.avatarsLocked) }
                    val methods = setting("authentication_methods") as? JsonObject
                    if (setting("authentication_methods") != null || setting("plan_type") != null) changes.add(Change.SignInMethods)
                    fun enabled(name: String): Boolean {
                        val method = methods?.get(name)
                        val value = if (method is JsonObject) method["enabled"] else method
                        return value == JsonPrimitive(true)
                    }
                    account = account.copy(nameRestricted = if (queue.namesLocked) true else flag("name_changes_disabled") ?: account.nameRestricted,
                        emailRestricted = flag("email_changes_disabled") ?: account.emailRestricted,
                        password = if (methods == null) account.password else enabled("Email"),
                        passwordLogin = if (methods == null) account.passwordLogin else enabled("Email") || enabled("LDAP"))
                    notifications = notifications.copy(push = flag("push_notifications_enabled") ?: notifications.push,
                        digest = flag(DIGESTS) ?: notifications.digest, emailContent = flag(EMAIL_CONTENT) ?: notifications.emailContent)
                }
                if (groupSettings != before) changes.add(groupSettings)
                codeDefault?.let { changes.add(Change.CodeDefault(it)) }
                if (previewsChanged) changes.add(previews())
                gifRating?.let {
                    changes.add(Change.GifSettings)
                    changes.add(Change.Gifs(gifs(it)))
                }
                if (topicRules != previousTopics) changes.add(Change.Topics(topicRules))
                if (previousGuests != guestSettings) {
                    changes.add(Change.Guests(queue.level, guestSettings.toMap()))
                    changes.add(Change.OrganizationPermissions)
                }
                if (messagePolicy != previousMessages) changes.add(Change.MessageRules(messagePolicy))
                if (creation != previousCreation) creation?.let { changes.add(Change.ChannelCreation(it)) }
                if (retentionPolicy() != previousRetention) changes.add(Change.Retention(retentionPolicy()))
                if (userPolicy != previousUserPolicy) changes.add(userPolicy)
                newPolicy?.let { changes.add(it) }
                val updates = batch.filter { it.string("type") == "realm_emoji" }
                if (updates.isNotEmpty()) {
                    emoji = emoji.updatedEmoji(updates)
                    changes.add(Change.EmojiList(emoji))
                }
                if (calls.options() != previousCalls) changes.add(Change.Calls(calls.options()))
                if (avatar != previousAvatar) avatar?.let { changes.add(it) }
                if (account != previousAccount) changes.add(Change.AccountPolicy(account))
                val words = batch.lastOrNull { it.string("type") == "alert_words" }?.get("alert_words") as? JsonArray
                if (words != null) changes.add(Change.Alerts(words.mapNotNull { (it as? JsonPrimitive)?.content }))
                batch.asReversed().firstNotNullOfOrNull { it.moderationChannel() }?.let { changes.add(queue.reporting(it)) }
                val muted = batch.lastOrNull { it.string("type") == "muted_users" }?.get("muted_users") as? JsonArray
                if (muted != null) changes.add(Change.MutedUsers(muted.mapNotNull { (it as? JsonObject)?.number("id") }.toSet()))
                changes.addAll(batch.availabilityUpdates(statuses))
                val settings = batch.privacyUpdates()
                if (settings.isNotEmpty()) changes.add(Change.PrivacySettings(settings))
                val preferences = batch.preferenceUpdates(queue.canSummarize)
                if (preferences.isNotEmpty() || notifications != previousOptions) {
                    val cleared = preferences.any { (key, value) -> key == Preference.DraftSync && value == Setting.Toggle(false) }
                    changes.add(Change.Preferences(preferences.toMap(), notifications, draftsCleared = cleared))
                }
                val typing = batch.mapNotNull { it.typingUpdate(me) }.toMap()
                if (typing.isNotEmpty()) changes.add(Change.Typing(typing))
                val topics = batch.mapNotNull { event ->
                    if (event.string("type") != "user_topic") return@mapNotNull null
                    Policy(event.number("stream_id") ?: return@mapNotNull null, event.string("topic_name") ?: return@mapNotNull null,
                        event.number("visibility_policy")?.toInt() ?: return@mapNotNull null, event.number("last_updated"))
                }
                if (topics.isNotEmpty()) changes.add(Change.Visibility(topics.visibility()))
                if (changes.isNotEmpty()) emit(changes)
                // Heartbeats and unknown future event types still advance the cursor.
                if (batch.isNotEmpty()) cursor = batch.maxOf { it.number("id")!! } else delay(500)
            }
        } catch (_: ExpiredQueue) {
            expired = true
        } catch (failure: ChatFailure) {
            if (failure.problem == Problem.RateLimit) backoff = 60_000L
            if (failure.problem == Problem.Credentials || failure.problem == Problem.Forbidden) {
                emit(setOf(Change.Disconnected, Change.AccessDenied))
                return@flow
            }
        } finally {
            registration?.let { echoQueue.compareAndSet(it.queue, null) }
            if (!expired && registration != null) releaseQueue(registration.queue)
        }
        emit(setOf(Change.Disconnected))
        delay(backoff)
        backoff = (backoff * 2).coerceAtMost(60_000L)
    }
}
