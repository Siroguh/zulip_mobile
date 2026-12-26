package chat.zurill.core

import org.jsoup.Jsoup

enum class OrganizationType(val code: Int) {
    Unspecified(0), Business(10), OpenSource(20), NonprofitEducation(30), CommercialEducation(35), Research(40),
    Event(50), Nonprofit(60), Government(70), PoliticalGroup(80), Community(90), Personal(100), Other(1000);

    companion object { const val LEVEL = 128 }
}

/** A missing or unfamiliar type leaves the public text independently editable. */
data class OrganizationProfile(val name: String, val description: String, val type: OrganizationType? = null,
                               val directoryConsent: Boolean? = null) {
    val nameLength get() = name.codePointCount(0, name.length)
    val descriptionLength get() = description.codePointCount(0, description.length)
    val valid get() = name.isNotBlank() && name.none { it.isISOControl() } && nameLength <= NAME_LIMIT &&
        descriptionLength <= DESCRIPTION_LIMIT && '\u0000' !in description

    fun canChangeTo(next: OrganizationProfile) = next.valid && next != this &&
        (directoryConsent == null) == (next.directoryConsent == null) &&
        (type == next.type || type != null && next.type != null && next.type != OrganizationType.Unspecified)

    fun applyEdits(original: OrganizationProfile, edited: OrganizationProfile) = OrganizationProfile(
        if (edited.name == original.name) name else edited.name,
        if (edited.description == original.description) description else edited.description,
        if (type == null || edited.type == original.type) type else edited.type,
        if (directoryConsent == null || original.directoryConsent == null || edited.directoryConsent == original.directoryConsent)
            directoryConsent else edited.directoryConsent ?: directoryConsent,
    )

    companion object {
        const val NAME_LIMIT = 40
        const val DESCRIPTION_LIMIT = 1000
        const val DIRECTORY_LEVEL = 129

        fun loginName(name: String?) = name?.takeIf { it.length <= NAME_LIMIT * 2 }?.line(NAME_LIMIT)

        // Discovery supplies rendered HTML, unlike the editable Markdown in the admin panel.
        fun loginDescription(html: String): String? {
            if (html.length > 16 * 1024) return null
            return try {
                val body = Jsoup.parseBodyFragment(html).body()
                body.select("script, style, template, noscript, iframe, svg, [hidden], [aria-hidden=true], .message_embed, .spoiler-content").remove()
                body.text().line(DESCRIPTION_LIMIT)
            } catch (_: RuntimeException) { null } // A malformed profile must not prevent login.
        }
    }
}
