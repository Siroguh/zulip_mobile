package chat.zurill.server

import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Use only the register API for billing state. Web session creation and redirects belong to the browser. */
internal suspend fun Api.planAccess(userId: Long, level: Int): PlanAccess? {
    val identity = account ?: return null
    if (level < PlanAccess.MIN_LEVEL || userId <= 0 || Account.origin(identity.origin) != identity.origin) return null
    val actor = get<JsonObject>("users/me")
    if (actor["result"] != JsonPrimitive("success") || actor["user_id"] != JsonPrimitive(userId) || actor["is_active"] != JsonPrimitive(true) ||
        actor["is_bot"] != JsonPrimitive(false) || actor["is_imported_stub"]?.let { it != JsonPrimitive(false) } == true ||
        actor["is_deleted"]?.let { it != JsonPrimitive(false) } == true) return null
    val role = userRole(actor.integer("role") ?: return null, false)
    if (role == UserRole.Guest || role == UserRole.Unknown) return null
    val groupBased = level >= OrganizationRule.Billing.level
    if (!groupBased && role != UserRole.Owner && actor["is_billing_admin"] != JsonPrimitive(true)) return null

    val types = if (groupBased) """["realm","realm_billing","realm_user_groups"]""" else """["realm"]"""
    val data = post("register", mapOf("event_types" to "[]", "fetch_event_types" to types, "include_subscribers" to "false"))
    val queue = data.string("queue_id")?.takeIf { it.isNotBlank() } ?: throw ChatFailure(Problem.Server)
    try {
        if (account !== identity || data["result"] != JsonPrimitive("success") || data.integer("zulip_feature_level") != level ||
            "demo_organization_scheduled_deletion_date" in data) return null
        val origin = identity.origin
        fun matches(value: JsonElement?) = value == JsonPrimitive(origin) || value == JsonPrimitive("$origin/")
        val required = if (level >= 257) "realm_url" else "realm_uri"
        if (required !in data || listOfNotNull(data["realm_url"], data["realm_uri"]).any { !matches(it) }) return null
        val plan = when (data.integer("realm_plan_type")) {
            1 -> OrganizationPlan.SelfHosted
            2 -> OrganizationPlan.Free
            3 -> OrganizationPlan.Standard
            10 -> OrganizationPlan.Plus
            else -> return null // Sponsored Standard (4) and unknown plans have no management action.
        }
        if (groupBased && !withContext(Dispatchers.Default) { data.billingAccess(userId) }) return null
        val pending = if (groupBased) (data["realm_billing"] as? JsonObject)?.get("has_pending_sponsorship_request") else null
        val type = data.integer("realm_org_type")?.let { code -> OrganizationType.entries.find { it.code == code } }
        return PlanAccess(WorkspaceId(origin, userId), role, plan, type, (pending as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
    } finally {
        releaseQueue(queue)
    }
}

private fun JsonObject.integer(key: String) = (get(key) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull

private fun JsonObject.billingAccess(userId: Long): Boolean {
    val permission = get("realm_${OrganizationRule.Billing.field}").grant() ?: return false
    if (userId in permission.users) return true
    val groups = mutableMapOf<Long, UserGroup>()
    for (item in get("realm_user_groups") as? JsonArray ?: return false) {
        val row = item as? JsonObject ?: return false
        val id = row["id"].permissionId() ?: return false
        if (id in groups) return false
        val members = row["members"].permissionIds() ?: return false
        val subgroups = row["direct_subgroup_ids"].permissionIds() ?: return false
        groups[id] = UserGroup(id, "", "", members, subgroups,
            inactive = row["deactivated"]?.let { it != JsonPrimitive(false) } == true)
    }
    return GroupDirectory(groups, emptyList()).allows(permission, userId)
}
