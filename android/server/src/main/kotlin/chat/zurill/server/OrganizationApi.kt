package chat.zurill.server

import chat.zurill.core.*
import java.time.DayOfWeek
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

@Serializable internal class ExportConsentResponse(@SerialName("export_consents") private val users: List<Row>) {
    @Serializable class Row(@SerialName("user_id") val id: Long, val consented: Boolean,
                            @SerialName("email_address_visibility") val audience: Int? = null)

    fun snapshot(): List<ExportConsent> {
        val seen = mutableSetOf<Long>()
        return users.map { user ->
            if (user.id <= 0 || !seen.add(user.id)) throw ChatFailure(Problem.Server)
            ExportConsent(user.id, user.consented, Setting.EmailAudience.entries.find { it.code == user.audience })
        }
    }
}

internal fun retentionPolicy(days: Int, plan: Int, level: Int) = retention(days)?.let {
    RetentionPolicy(it, level >= 91 && plan in setOf(1, 3, 4, 10))
}

/** Use a short-lived snapshot to recheck the effective default before an organization-wide change. */
internal suspend fun Api.organizationDefaults(): OrganizationDefaults {
    val data = post("register", mapOf("event_types" to "[]", "fetch_event_types" to "[\"realm\",\"realm_user_settings_defaults\",\"realm_playgrounds\"]",
        "include_subscribers" to "false"))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        fun integer(key: String) = (data[key] as? JsonPrimitive)?.intOrNull ?: throw ChatFailure(Problem.Server)
        val level = integer("zulip_feature_level")
        val retention = retentionPolicy(integer("realm_message_retention_days"), integer("realm_plan_type"), level)
            ?: throw ChatFailure(Problem.Server)
        val emails = (data["realm_send_welcome_emails"] as? JsonPrimitive)?.booleanOrNull
        val message = (data["realm_welcome_message_custom_text"] as? JsonPrimitive)?.takeIf { level >= 416 && it.isString }?.content
        val fields = data["realm_user_settings_defaults"] as? JsonObject
        val defaults = fields?.privacy().orEmpty()
        val privacy = buildMap {
            for (key in OrganizationPrivacy.entries) {
                if (level < key.level) continue
                val value = when (val setting = key.default) {
                    null -> (data["realm_enable_read_receipts"] as? JsonPrimitive)?.booleanOrNull
                    else -> defaults[setting]
                }
                if (value != null) put(key, value)
            }
        }
        val newUsers = fields?.let {
            fun enabled(name: String) = (data[name] as? JsonPrimitive)?.booleanOrNull == true
            PreferenceState(it.preferences(enabled("server_can_summarize_topics")), NotificationOptions(it.sounds(), enabled("realm_push_notifications_enabled"),
                enabled("realm_digest_emails_enabled"), cloud = false, emailContent = data["realm_$EMAIL_CONTENT"] != JsonPrimitive(false)),
                level, it.emojiChoices()).newUserSettings()
        } ?: PreferenceState()
        val tag = (data["realm_default_code_block_language"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val code = if (level >= 196 && tag != null) data["realm_playgrounds"].playgroundList()?.let { CodeSettings(tag, it) } else null
        return OrganizationDefaults(retention, WelcomeSettings(emails, message), level, privacy, newUsers,
            language = zulipLanguage(data.string("realm_default_language")), code = code,
            fullContentAccess = level >= 438 && data["realm_owner_full_content_access"] == JsonPrimitive(true), joining = data.joinPolicy(),
            signIn = data.signInMethods(level), externalProviders = data.externalProviders(),
            permissions = data.organizationRules(level, integer("realm_plan_type")), gifs = data.gifPolicy(level),
            previews = data.previewSettings(level), messages = data.messageSettings(level), profile = data.organizationProfile(level),
            identity = data.identityRules(level), calls = data.callPolicy(level), defaultAvatar = data.defaultAvatar(level),
            moderation = data.moderation(level), notices = data.notices(level), notifications = data.notificationPolicy(level),
            images = data.organizationImages(level), deletion = data.deletionPolicy(level),
            resetLanguage = zulipLanguage(fields?.string("default_language")))
    } finally {
        releaseQueue(queue)
    }
}

private fun JsonObject.deletionPolicy(level: Int): DeletionPolicy? {
    if (level < DeletionPolicy.LEVEL) return null
    val deadline = get("demo_organization_scheduled_deletion_date")
    if (deadline != null) {
        val seconds = (deadline as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: return null
        return DeletionPolicy(null, null, seconds).takeIf { it.valid }
    }
    val min = get("server_min_deactivated_realm_deletion_days") ?: return null
    val max = get("server_max_deactivated_realm_deletion_days") ?: return null
    fun days(value: JsonElement) = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    return DeletionPolicy(if (min == JsonNull) null else days(min) ?: return null,
        if (max == JsonNull) null else days(max) ?: return null).takeIf { it.valid }
}

internal const val EMAIL_CONTENT = "message_content_allowed_in_email_notifications"
internal const val ENCRYPTED_PUSH = "require_e2ee_push_notifications"
internal const val DIGESTS = "digest_emails_enabled"
internal const val DIGEST_DAY = "digest_weekday"

internal fun JsonObject.notificationPolicy(level: Int): NotificationPolicy? {
    fun flag(name: String) = (get("realm_$name") as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    val day = (get("realm_$DIGEST_DAY") as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
        ?.takeIf { it in 0..6 }?.let { DayOfWeek.of(it + 1) }
    return NotificationPolicy(flag(DIGESTS), day, flag(EMAIL_CONTENT), flag(ENCRYPTED_PUSH)).supported(level)
}

internal val DefaultAvatar.code get() = when (this) {
    DefaultAvatar.Jdenticon -> "J"
    DefaultAvatar.Gravatar -> "G"
}

internal val Announcement.property get() = when (this) {
    Announcement.Channels -> "new_stream_announcements_stream_id"
    Announcement.Users -> "signup_announcements_stream_id"
    Announcement.Updates -> "zulip_update_announcements_stream_id"
}

internal const val CHANNEL_EVENTS = "send_channel_events_messages"

internal fun JsonElement?.destinationId() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull
    ?.takeIf { it == -1L || it > 0 }

internal fun JsonObject.notices(level: Int): AutomatedNotices? {
    val destinations = buildMap {
        for (kind in Announcement.entries) {
            if (level < kind.level) continue
            val id = this@notices["realm_${kind.property}"].destinationId() ?: continue
            put(kind, id.takeIf { it > 0 })
        }
    }
    val events = (this["realm_$CHANNEL_EVENTS"] as? JsonPrimitive)?.takeIf { level >= AutomatedNotices.EVENTS_LEVEL && !it.isString }?.booleanOrNull
    return if (destinations.isEmpty() && events == null) null else AutomatedNotices(destinations, events)
}

internal fun activeChannelFields(level: Int) = buildMap {
    put(if (level >= 356) "include_all" else "include_all_active", "true")
    if (level >= 315) put("exclude_archived", "true")
}

// Require explicit access flags before describing the audience of an automated notice.
@Serializable internal class NoticeDirectory(private val streams: List<Row>) {
    @Serializable class Row(@SerialName("stream_id") val id: Long, val name: String,
        @SerialName("invite_only") val private: Boolean, @SerialName("is_web_public") val web: Boolean,
        @SerialName("is_archived") val archived: Boolean = false)

    fun active() = streams.filterNot { it.archived }.map { NoticeChannel(Channel(it.id, it.name, it.private), it.web) }
}

internal fun JsonObject.moderation(level: Int): Moderation? {
    if (level < Moderation.LEVEL) return null
    val id = this["realm_moderation_request_channel_id"].destinationId() ?: return null
    return Moderation(id.takeIf { it > 0 })
}

internal fun JsonObject.defaultAvatar(level: Int) = if (level < DefaultAvatar.LEVEL) null else
    DefaultAvatar.entries.find { this["realm_default_avatar_source"] == JsonPrimitive(it.code) }

internal val IdentityRule.property get() = when (this) {
    IdentityRule.Name -> "name_changes_disabled"
    IdentityRule.Email -> "email_changes_disabled"
    IdentityRule.Picture -> "avatar_changes_disabled"
    IdentityRule.UniqueNames -> "require_unique_names"
}

internal fun JsonObject.identityRules(level: Int) = buildMap {
    for (rule in IdentityRule.entries) {
        if (level < rule.level) continue
        if (rule == IdentityRule.Name || rule == IdentityRule.Picture) {
            when (this@identityRules["server_${rule.property}"]) {
                JsonPrimitive(true) -> { put(rule, IdentityPolicy.ServerRequired); continue }
                JsonPrimitive(false) -> Unit
                else -> continue
            }
        }
        when (this@identityRules["realm_${rule.property}"]) {
            JsonPrimitive(true) -> put(rule, IdentityPolicy.On)
            JsonPrimitive(false) -> put(rule, IdentityPolicy.Off)
            else -> Unit
        }
    }
}

internal fun JsonElement?.previewSize(level: Int): PreviewSize? = if (level < 469) null else
    PreviewSize.entries.find { this == JsonPrimitive(it.percent) }

internal fun JsonObject.previewSettings(level: Int): PreviewSettings? {
    fun flag(name: String): Boolean? {
        if (this["server_$name"] != JsonPrimitive(true)) return null
        return (this["realm_$name"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
    }
    val settings = PreviewSettings(flag("inline_image_preview"), flag("inline_url_embed_preview"), this["realm_media_preview_size"].previewSize(level))
    return settings.takeUnless { it.images == null && it.websites == null && it.size == null }
}

internal suspend fun Api.setOrganizationLanguage(value: Setting.Language) {
    require(value in zulipLanguages)
    updateOrganization(mapOf("default_language" to value.code))
}

internal suspend fun Api.changeCodeSettings(change: CodeChange): Long? {
    when (change) {
        is CodeChange.Default -> updateOrganization(mapOf("default_code_block_language" to change.tag))
        is CodeChange.Add -> {
            val site = change.site
            val result = post("realm/playgrounds", mapOf("name" to site.name, "pygments_language" to site.language, "url_template" to site.template))
            result.requireApplied()
            return result.number("id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
        }
        is CodeChange.Remove -> form<JsonObject>("DELETE", "realm/playgrounds/${change.site.id}", emptyMap()).requireApplied()
    }
    return null
}

internal suspend fun Api.setOrganizationPrivacy(setting: OrganizationPrivacy, value: Boolean) {
    val key = setting.default
    if (key == null) updateOrganization(mapOf("enable_read_receipts" to value.toString()))
    else form<JsonObject>("PATCH", "realm/user_settings_defaults", mapOf(key.property to value.toString())).requireApplied()
}

internal suspend fun Api.setOrganizationRetention(value: MessageRetention) {
    require(value != MessageRetention.Inherit)
    updateOrganization(mapOf("message_retention_days" to value.wire))
}

internal suspend fun Api.setWelcome(changes: WelcomeSettings) {
    require(!changes.empty)
    updateOrganization(buildMap {
        changes.emails?.let { put("send_welcome_emails", it.toString()) }
        changes.message?.let { put("welcome_message_custom_text", it) }
    })
}

internal suspend fun Api.updateOrganization(fields: Map<String, String>) {
    form<JsonObject>("PATCH", "realm", fields).requireApplied()
}

internal suspend fun Api.sendWelcomeTest(text: String): Long {
    val result = post("realm/test_welcome_bot_custom_message", mapOf("welcome_message_custom_text" to text))
    result.requireApplied()
    return result.number("message_id")?.takeIf { it > 0 } ?: throw ChatFailure(Problem.Server)
}

internal fun JsonObject.requireApplied() {
    if (string("result") != "success" || get("ignored_parameters_unsupported")?.let { (it as? JsonArray)?.isEmpty() != true } == true)
        throw ChatFailure(Problem.Server)
}
