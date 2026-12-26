package chat.zurill.server

import chat.zurill.core.*
import kotlinx.serialization.json.*

// Zulip prepares plain text for encrypted mobile notifications. Fail closed if
// unexpected HTML or a raw spoiler fence arrives in place of that summary.
private val htmlTag = Regex("<[/!a-z]", RegexOption.IGNORE_CASE)
private val spoilerFence = Regex("(?:```|~~~)\\s*spoiler", RegexOption.IGNORE_CASE)

internal fun JsonObject.alertPreview(target: AlertTarget, details: AlertDetails, push: Boolean): AlertPreview? {
    fun field(key: String) = (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content
    val text = if (!details.message) null else field("content")?.let { content ->
        when {
            content.length > 32_768 || spoilerFence.containsMatchIn(content) -> null
            push -> content.takeUnless { htmlTag.containsMatchIn(it) || "content_type" in this && field("content_type") != "text/plain" }
            field("content_type") != "text/html" -> null
            else -> try { MessageBody(content).preview } catch (_: Exception) { null }
        }
    }
    return details.preview(field("sender_full_name"), field(if (push) "channel_name" else "display_recipient"),
        field(if (push) "topic" else "subject"), target.participants?.size, text)
}
