package chat.zurill.core

/** Both keyboard and IME pastes must leave the text on either side untouched. */
internal fun Selection.replaces(before: Selection): Boolean {
    val suffix = before.text.length - before.end
    return start == end && start >= before.start && text.length - start == suffix &&
        text.regionMatches(0, before.text, 0, before.start) && text.regionMatches(start, before.text, before.end, suffix)
}

/** Keep the literal insertion separate from any shortened links displayed by the editor. */
class PastedText private constructor(private val start: Int, private val plain: Selection, val current: Selection) {
    companion object {
        fun from(before: Selection, after: Selection): PastedText? {
            if (after.start - before.start < 2000 || !after.replaces(before) ||
                after.text.codePointCount(before.start, after.start) < 2000) return null
            return PastedText(before.start, after, after)
        }
    }

    fun displayed(selection: Selection, links: LinkPaste?): PastedText? = when {
        selection == plain -> this
        links?.plain == plain && links.current == selection -> PastedText(start, plain, selection)
        else -> null
    }

    internal fun file(): Upload {
        val bytes = plain.text.substring(start, plain.start).encodeToByteArray(throwOnInvalidSequence = true)
        return Upload("pasted-text.txt", "text/plain", bytes.size.toLong()) { bytes.inputStream() }
    }

    internal fun replace(link: String) = Selection(current.text, start, current.start).insert(link)
}

internal class PasteConversion(val paste: PastedText, val valid: () -> Boolean, val replace: (Selection) -> Unit)
