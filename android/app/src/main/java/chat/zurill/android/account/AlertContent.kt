package chat.zurill.android.account

import android.app.Notification
import chat.zurill.core.AlertDetails
import chat.zurill.core.AlertPreview

internal class AlertContent(val title: String, val text: String, val visibility: Int)

internal fun alertContent(title: String, text: String, preview: AlertPreview?, summary: Boolean, unlocked: Boolean, details: AlertDetails,
                          direct: (Int) -> String): AlertContent {
    val allowed = details.forDelivery(unlocked)
    // Android can hide the entire group when the summary is secret. Keep its text generic.
    val visibility = if (allowed.lockScreen) Notification.VISIBILITY_PRIVATE else Notification.VISIBILITY_SECRET
    if (summary || preview == null) return AlertContent(title, text, visibility)
    val destination = if (allowed.destination) preview.directSize?.let(direct) ?: preview.thread else null
    val heading = listOfNotNull(preview.sender.takeIf { allowed.sender }, destination).joinToString(" · ")
    return AlertContent(heading.ifEmpty { title }, preview.text?.takeIf { allowed.message } ?: text, visibility)
}
