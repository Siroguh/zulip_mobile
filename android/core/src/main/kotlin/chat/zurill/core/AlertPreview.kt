package chat.zurill.core

/** Local to one login. These switches never opt into delivery or change its scope. */
data class AlertDetails(val sender: Boolean = false, val destination: Boolean = false, val message: Boolean = false,
                        val lockScreen: Boolean = false) {
    fun hidesAnyOf(old: AlertDetails) = old.sender && !sender || old.destination && !destination || old.message && !message ||
        old.lockScreen && !lockScreen

    /** Check before extracting a preview and again at delivery. An in-flight alert cannot
     * acquire more visibility if the phone unlocks or the account changes its choices. */
    fun forDelivery(unlocked: Boolean, current: AlertDetails = this) =
        if (this == current && (unlocked || lockScreen)) this else AlertDetails()

    fun preview(senderName: String?, channel: String?, topic: String?, directSize: Int?, text: String?): AlertPreview? {
        if (!sender && !destination && !message) return null
        val name = if (sender) senderName?.line(60) else null
        val thread = if (destination && directSize == null) channel?.line(60)?.let {
            val label = topic?.line(80)
            if (label == null) "#$it" else "#$it › $label"
        } else null
        // A DM destination alone must not reveal the sender or the other recipients.
        val people = directSize?.takeIf { destination && it > 0 }
        val body = if (message) text?.line(180) else null
        if (name == null && thread == null && people == null && body == null) return null
        return AlertPreview(name, thread, people, body)
    }
}

/** Transient display text. Never part of a route, stored record, intent or diagnostic. */
class AlertPreview internal constructor(val sender: String?, val thread: String?, val directSize: Int?, val text: String?)

private val separators = Regex("[\\p{Z}\\p{Cc}\\u061c\\u200e\\u200f\\u202a-\\u202e\\u2066-\\u2069]+")

internal fun String.line(limit: Int): String? {
    val value = replace(separators, " ").trim().ifEmpty { return null }
    return if (value.codePointCount(0, value.length) <= limit) value
        else value.substring(0, value.offsetByCodePoints(0, limit - 1)) + "…"
}
