package chat.zurill.core

import java.util.regex.Pattern

/** Index only the bundled Unicode choices. Names alone cannot distinguish a
 * custom image from a built-in, or even two generations of a custom image. */
class EmojiDisplay internal constructor(choices: List<EmojiChoice>) {
    private val codes = choices.associateBy { it.emoji.code }
    private val glyphs = choices.associateBy { it.text }
    private val initials = glyphs.keys.mapTo(hashSetOf()) { it.first() }
    private val grapheme = Pattern.compile("\\X")

    fun choice(emoji: Emoji): EmojiChoice? = if (emoji.type == "unicode_emoji") codes[emoji.code] else null

    /** Zulip wraps emoji in spans. Literal Unicode also occurs in older messages
     * and previews. Only match complete graphemes, never part of a skin tone or ZWJ sequence. */
    fun expand(spans: List<Run>): List<Run> = buildList {
        for (span in spans) {
            val text = span.text
            if (span.code || span.emojiSource != null || span.image != null || span.time != null || span.mention != null || span.group != null) {
                add(span)
                continue
            }
            if (span.unicode != null) {
                val choice = choice(span.unicode)
                add(if (choice == null) span else span.copy(text = choice.text, unicode = choice.emoji))
                continue
            }
            if (text.none { it >= '\u00a9' && it in initials || it == '\u20e3' }) {
                add(span)
                continue
            }
            val breaks = grapheme.matcher(text)
            var start = 0
            while (breaks.find()) {
                val left = breaks.start()
                if (breaks.end() == left + 1 && text[left] < '\u00a9') continue
                val choice = glyphs[breaks.group()] ?: continue
                if (start < left) add(span.copy(text = text.substring(start, left)))
                add(span.copy(text = choice.text, unicode = choice.emoji))
                start = breaks.end()
            }
            if (start == 0) add(span) else if (start < text.length) add(span.copy(text = text.substring(start)))
        }
    }
}
