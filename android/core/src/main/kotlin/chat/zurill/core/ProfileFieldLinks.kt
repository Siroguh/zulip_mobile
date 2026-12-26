package chat.zurill.core

private const val USERNAME = "%(username)s"
internal val profileLinkKinds = setOf(FieldKind.Link, FieldKind.External, FieldKind.People)
private val component = requireNotNull(LinkTemplate.parse("{username}"))
private val hostLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")

data class ProfileWebsite(val url: String, val origin: String)

/** Templates and visibility belong to one live registration. No URL is fetched for display. */
data class ProfileFieldLinks internal constructor(private val patterns: Map<String, String>, internal val muted: Set<Long>) {
    fun people(owner: Long, field: ProfileField): List<Person> {
        if (owner <= 0 || field.id <= 0 || owner in muted || field.kind != FieldKind.People) return emptyList()
        return field.people.filter { it.id > 0 && it.id !in muted && it.id !in field.unresolvedPeople && it.name.isNotBlank() }
    }

    fun website(owner: Long, field: ProfileField): ProfileWebsite? {
        if (owner <= 0 || field.id <= 0 || owner in muted || field.kind !in profileLinkKinds ||
            !field.value.safeText() || field.value.isBlank()) return null
        val url = when (field.kind) {
            FieldKind.Link -> field.value
            FieldKind.External -> {
                val pattern = if (field.provider == null) field.pattern else patterns[field.provider] ?: return null
                pattern.expandAccount(field.value) ?: return null
            }
            else -> return null
        }
        if (url.length > LinkTemplate.MAX_URL) return null
        return ProfileWebsite(url, url.httpsOrigin() ?: return null)
    }
}

private fun String.safeText() = length <= LinkTemplate.MAX_URL && none {
    it == '\\' || it.isISOControl() || it.category == CharCategory.FORMAT
}

private fun String.expandAccount(username: String): String? {
    // A standalone placeholder (e.g. Mastodon) calls for the full profile URL.
    if (this == USERNAME) return username
    if (!safeText() || !startsWith("https://", true) || username == "." || username == "..") return null
    val placeholder = indexOf(USERNAME)
    if (placeholder < 0 || placeholder != lastIndexOf(USERNAME)) return null
    val delimiter = indexOfAny(charArrayOf('/', '?', '#'), startIndex = "https://".length)
    if (delimiter == -1 || placeholder < delimiter) {
        // Providers such as Medium allow exactly one DNS label before a fixed suffix.
        if (!startsWith("https://$USERNAME.", true) || !hostLabel.matches(username)) return null
        return replace(USERNAME, username)
    }
    val encoded = component.expand(mapOf("username" to username)) ?: return null
    return replace(USERNAME, encoded)
}
