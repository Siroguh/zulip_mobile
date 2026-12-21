package chat.rill.server

import chat.rill.core.OrganizationProfile
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal fun JsonObject.organizationProfile(): OrganizationProfile? {
    fun text(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val name = text("realm_name") ?: return null
    val description = text("realm_description") ?: return null
    return OrganizationProfile(name, description).takeIf { it.valid }
}

internal suspend fun Api.updateProfile(before: OrganizationProfile, next: OrganizationProfile) {
    require(next.valid && next != before)
    updateOrganization(buildMap {
        if (before.name != next.name) put("name", next.name)
        if (before.description != next.description) put("description", next.description)
    })
}
