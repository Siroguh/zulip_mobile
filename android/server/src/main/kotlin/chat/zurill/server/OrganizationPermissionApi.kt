package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

internal val OrganizationRule.field get() = when (this) {
    OrganizationRule.PublicChannel -> "can_create_public_channel_group"
    OrganizationRule.PrivateChannel -> "can_create_private_channel_group"
    OrganizationRule.WebChannel -> "can_create_web_public_channel_group"
    OrganizationRule.AddSubscribers -> "can_add_subscribers_group"
    OrganizationRule.TopicPolicy -> "can_set_topics_policy_group"
    OrganizationRule.DeletePolicy -> "can_set_delete_message_policy_group"
    OrganizationRule.StartDirect -> "direct_message_initiator_group"
    OrganizationRule.Direct -> "direct_message_permission_group"
    OrganizationRule.MentionMany -> "can_mention_many_users_group"
    OrganizationRule.MoveWithin -> "can_move_messages_between_topics_group"
    OrganizationRule.MoveAcross -> "can_move_messages_between_channels_group"
    OrganizationRule.Resolve -> "can_resolve_topics_group"
    OrganizationRule.DeleteOwn -> "can_delete_own_message_group"
    OrganizationRule.DeleteAny -> "can_delete_any_message_group"
    OrganizationRule.Summarize -> "can_summarize_topics_group"
    OrganizationRule.Invite -> "can_invite_users_group"
    OrganizationRule.InviteLink -> "create_multiuse_invite_group"
    OrganizationRule.Directory -> "can_access_all_users_group"
    OrganizationRule.CreateGroups -> "can_create_groups"
    OrganizationRule.ManageGroups -> "can_manage_all_groups"
    OrganizationRule.Emoji -> "can_add_custom_emoji_group"
    OrganizationRule.Bots -> "can_create_bots_group"
    OrganizationRule.IncomingBots -> "can_create_write_only_bots_group"
    OrganizationRule.Billing -> "can_manage_billing_group"
}

internal fun JsonElement?.permissionId() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }

internal fun JsonElement?.permissionIds(): Set<Long>? {
    val list = this as? JsonArray ?: return null
    return list.mapTo(mutableSetOf()) { it.permissionId() ?: return null }.takeIf { it.size == list.size }
}

// Never turn an incomplete previous value into a smaller audience for a conditional write.
internal fun JsonElement?.grant(): GroupPermission? {
    if (this is JsonPrimitive) return GroupPermission(emptySet(), setOf(permissionId() ?: return null))
    if (this !is JsonObject) return null
    return GroupPermission(this["direct_members"].permissionIds() ?: return null, this["direct_subgroups"].permissionIds() ?: return null)
}

internal const val WAITING_PERIOD = "waiting_period_threshold"
internal fun JsonElement?.waitingDays() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
internal const val SPECTATOR_ACCESS = "enable_spectator_access"
internal val webPublicPlans = setOf(1, 3, 4, 10)

internal val GuestSetting.field get() = when (this) {
    GuestSetting.Indicator -> "enable_guest_user_indicator"
    GuestSetting.DirectWarning -> "enable_guest_user_dm_warning"
}

internal fun JsonElement?.guestFlag() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull

internal fun JsonObject.organizationRules(level: Int, plan: Int): OrganizationRules? {
    if (level < 326) return null
    val metadata = this["server_supported_permission_settings"] as? JsonObject ?: return null
    val web = (this["realm_$SPECTATOR_ACCESS"] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull?.takeIf {
        this["server_web_public_streams_enabled"] == JsonPrimitive(true) && this["realm_plan_type"] == JsonPrimitive(plan) && plan in webPublicPlans
    }
    val options = metadata.rules("realm", OrganizationRule.entries) { it.field }.filterKeys { rule ->
        when (rule) {
            OrganizationRule.WebChannel -> web != null
            OrganizationRule.Summarize -> this["server_can_summarize_topics"] == JsonPrimitive(true)
            else -> true
        }
    }
    val values = buildMap {
        for (rule in options.keys) if (level >= rule.level) put(rule, this@organizationRules["realm_${rule.field}"].grant() ?: continue)
    }
    if (values.isEmpty()) return null
    val locked = buildSet {
        if (plan !in setOf(1, 10)) add(OrganizationRule.Directory)
        if (plan !in setOf(1, 3, 4, 10)) add(OrganizationRule.CreateGroups)
    }
    val waiting = this["realm_$WAITING_PERIOD"].waitingDays()
    return OrganizationRules(values, options.filterKeys { it in values }, locked,
        if (level >= 477) this["realm_workplace_users_group"].grant() else null, waiting,
        web?.takeIf { OrganizationRule.WebChannel in values }?.let { WebAccess(it, plan) },
        GuestSetting.entries.filter { level >= it.level }.mapNotNull { setting ->
            this["realm_${setting.field}"].guestFlag()?.let { setting to it }
        }.toMap())
}

// include_web_public alone omits archived channels. Review all public channel flags,
// without downloading metadata for private subscriptions.
@kotlinx.serialization.Serializable
internal class PublicChannels(private val streams: List<Row>) {
    @kotlinx.serialization.Serializable
    class Row(val stream_id: JsonElement, val name: String, val is_archived: JsonElement, val invite_only: JsonElement,
              val is_web_public: JsonElement, val history_public_to_subscribers: JsonElement)

    fun webPublic(): List<WebPublicChannel> {
        val seen = mutableSetOf<Long>()
        fun JsonElement.flag() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull ?: throw ChatFailure(Problem.Server)
        return streams.mapNotNull {
            val id = (it.stream_id as? JsonPrimitive)?.takeUnless { value -> value.isString }?.longOrNull
            val web = it.is_web_public.flag()
            if (id == null || id <= 0 || !seen.add(id) || it.invite_only.flag() || web && !it.history_public_to_subscribers.flag())
                throw ChatFailure(Problem.Server)
            if (web) WebPublicChannel(id, it.name, it.is_archived.flag()) else null
        }
    }
}

internal suspend fun Api.setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) {
    if (featureLevel < rule.level || old == value || value.users.isEmpty() && value.groups.isEmpty()) throw ChatFailure(Problem.Forbidden)
    val change = buildJsonObject { put("old", old.wire()); put("new", value.wire()) }
    updateOrganization(mapOf(rule.field to change.toString()))
}
