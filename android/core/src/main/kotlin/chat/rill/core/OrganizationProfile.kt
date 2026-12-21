package chat.rill.core

/** Public text on the organization's sign-in and registration pages. */
data class OrganizationProfile(val name: String, val description: String) {
    val nameLength get() = name.codePointCount(0, name.length)
    val descriptionLength get() = description.codePointCount(0, description.length)
    val valid get() = name.isNotBlank() && name.none { it.isISOControl() } && nameLength <= NAME_LIMIT &&
        descriptionLength <= DESCRIPTION_LIMIT && '\u0000' !in description

    fun applyEdits(original: OrganizationProfile, edited: OrganizationProfile) = OrganizationProfile(
        if (edited.name == original.name) name else edited.name,
        if (edited.description == original.description) description else edited.description,
    )

    companion object {
        const val NAME_LIMIT = 40
        const val DESCRIPTION_LIMIT = 1000
    }
}
