package chat.zurill.server

import chat.zurill.core.OrganizationProfile
import chat.zurill.core.OrganizationType
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal const val DIRECTORY_CONSENT = "want_advertise_in_communities_directory"

internal fun JsonObject.organizationProfile(level: Int): OrganizationProfile? {
    fun text(field: String) = (get(field) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val name = text("realm_name") ?: return null
    val description = text("realm_description") ?: return null
    val type = if (level < OrganizationType.LEVEL) null else OrganizationType.entries.find { this["realm_org_type"] == JsonPrimitive(it.code) }
    val consent = if (level < OrganizationProfile.DIRECTORY_LEVEL) null else when (this["realm_$DIRECTORY_CONSENT"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> null
    }
    return OrganizationProfile(name, description, type, consent).takeIf { it.valid }
}

internal suspend fun Api.updateProfile(before: OrganizationProfile, next: OrganizationProfile) {
    require(before.canChangeTo(next))
    updateOrganization(buildMap {
        if (before.name != next.name) put("name", next.name)
        if (before.description != next.description) put("description", next.description)
        if (before.type != next.type) put("org_type", requireNotNull(next.type).code.toString())
        if (before.directoryConsent != next.directoryConsent) put(DIRECTORY_CONSENT, requireNotNull(next.directoryConsent).toString())
    })
}
