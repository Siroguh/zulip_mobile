package chat.zurill.core

import java.text.Normalizer
import java.util.Locale

// Registration supplies the current code, but no list. These are the public Zulip
// web client's language_list codes meeting the server's 5% translation threshold.
val zulipLanguages = listOf(
    "ar", "be", "bg", "ca", "cs", "cy", "da", "de", "el", "en", "en-gb", "es", "et", "fa", "fi", "fr", "gu", "hi",
    "hr", "hu", "id", "it", "ja", "ko", "mn", "nl", "pl", "pt", "pt-pt", "ro", "ru", "si", "sl", "sr", "sv", "ta",
    "tl", "tr", "uk", "vi", "zh-hans", "zh-tw",
).map { Setting.Language(it) }

private val codePattern = Regex("[a-z]{2,3}(?:-[a-z0-9]{2,8}){0,2}")
fun zulipLanguage(code: String?): Setting.Language? = code?.takeIf(codePattern::matches)?.let { Setting.Language(it) }

private val accents = Regex("\\p{M}+")
private fun String.searchKey() = Normalizer.normalize(lowercase(), Normalizer.Form.NFD).replace(accents, "")

data class LanguageChoice(val value: Setting.Language, val name: String, val translated: String) {
    private val search = "$name $translated ${value.code} ${Locale.forLanguageTag(value.code).getDisplayName(Locale.ENGLISH)}".searchKey()
    fun matches(query: String) = query.trim().searchKey().split(' ').all(search::contains)
}

fun Setting.Language.choice(display: Locale): LanguageChoice {
    val locale = Locale.forLanguageTag(code)
    return LanguageChoice(this, locale.getDisplayName(locale).ifBlank { code }, locale.getDisplayName(display))
}
