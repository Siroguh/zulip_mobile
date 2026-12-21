package chat.rill.server

import chat.rill.core.*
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

// Never turn an incomplete previous value into a smaller audience for a conditional write.
internal fun JsonElement?.grant(): GroupPermission? {
    fun JsonElement.id() = (this as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull?.takeIf { it > 0 }
    if (this is JsonPrimitive) return GroupPermission(emptySet(), setOf(id() ?: return null))
    if (this !is JsonObject) return null
    fun ids(name: String): Set<Long>? {
        val list = this[name] as? JsonArray ?: return null
        return list.mapTo(mutableSetOf()) { it.id() ?: return null }.takeIf { it.size == list.size }
    }
    return GroupPermission(ids("direct_members") ?: return null, ids("direct_subgroups") ?: return null)
}

internal const val WAITING_PERIOD = "waiting_period_threshold"

internal fun JsonObject.organizationRules(level: Int, plan: Int): OrganizationRules? {
    if (level < 326) return null
    val metadata = this["server_supported_permission_settings"] as? JsonObject ?: return null
    val options = metadata.rules("realm", OrganizationRule.entries) { it.field }.filterKeys { rule ->
        when (rule) {
            OrganizationRule.WebChannel -> this["server_web_public_streams_enabled"] == JsonPrimitive(true) &&
                this["realm_enable_spectator_access"] == JsonPrimitive(true)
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
    val waiting = (this["realm_$WAITING_PERIOD"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it >= 0 }
    return OrganizationRules(values, options.filterKeys { it in values }, locked,
        if (level >= 477) this["realm_workplace_users_group"].grant() else null, waiting)
}

internal suspend fun Api.setOrganizationPermission(rule: OrganizationRule, old: GroupPermission, value: GroupPermission) {
    if (featureLevel < rule.level || old == value || value.users.isEmpty() && value.groups.isEmpty()) throw ChatFailure(Problem.Forbidden)
    val change = buildJsonObject { put("old", old.wire()); put("new", value.wire()) }
    updateOrganization(mapOf(rule.field to change.toString()))
}
