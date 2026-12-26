package chat.zurill.core

data class CodeSettings(val defaultTag: String, val sites: List<Playground>) {
    fun supports(tag: String) = tag.isEmpty() || CodeLanguages.knownTag(tag) ||
        sites.any { it.language == tag && CodeLanguages.custom(tag) }

    fun allows(change: CodeChange): Boolean = when (change) {
        is CodeChange.Default -> change.tag != defaultTag && supports(change.tag)
        is CodeChange.Add -> change.site.let { site ->
            site.id == 0L && site.name.isNotBlank() && site.name == site.name.trim() && site.name.none(Char::isISOControl) &&
                site.origin != null && CodeLanguages.playable(site.language) && !duplicate(site)
        }
        is CodeChange.Remove -> change.site in sites
    }

    fun duplicate(site: Playground) = sites.any { it.language == site.language && it.name == site.name }

    fun applied(change: CodeChange, previous: CodeSettings, created: Long?): Boolean = when (change) {
        is CodeChange.Default -> defaultTag == change.tag
        is CodeChange.Add -> sites.any { it == change.site.copy(id = it.id) && (created == null || it.id == created) }
        is CodeChange.Remove -> sites.none { it.id == change.site.id } &&
            (previous.defaultTag != change.site.language || defaultTag.isEmpty())
    }
}

sealed interface CodeChange {
    data class Default(val tag: String) : CodeChange
    data class Add(val site: Playground) : CodeChange
    data class Remove(val site: Playground) : CodeChange
}
