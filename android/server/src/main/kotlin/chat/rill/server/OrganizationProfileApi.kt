package chat.rill.server

import chat.rill.core.OrganizationProfile
import chat.rill.core.OrganizationType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.organizationProfile(level: Int): OrganizationProfile? {
    fun text(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val name = text("realm_name") ?: return null
    val description = text("realm_description") ?: return null
    val type = if (level < OrganizationType.LEVEL) null else OrganizationType.entries.find { this["realm_org_type"] == JsonPrimitive(it.code) }
    return OrganizationProfile(name, description, type).takeIf { it.valid }
}

internal suspend fun Api.updateProfile(before: OrganizationProfile, next: OrganizationProfile) {
    require(before.canChangeTo(next))
    updateOrganization(buildMap {
        if (before.name != next.name) put("name", next.name)
        if (before.description != next.description) put("description", next.description)
        if (before.type != next.type) put("org_type", requireNotNull(next.type).code.toString())
    })
}
