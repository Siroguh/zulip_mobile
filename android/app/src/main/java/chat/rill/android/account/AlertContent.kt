package chat.rill.android.account

import chat.rill.core.AlertPreview

internal class AlertContent(val title: String, val text: String)

internal fun alertContent(title: String, text: String, preview: AlertPreview?, summary: Boolean, unlocked: Boolean,
                          direct: (Int) -> String): AlertContent {
    if (!unlocked || summary || preview == null) return AlertContent(title, text)
    val destination = preview.directSize?.let(direct) ?: preview.thread
    val heading = listOfNotNull(preview.sender, destination).joinToString(" · ")
    return AlertContent(heading.ifEmpty { title }, preview.text ?: text)
}
