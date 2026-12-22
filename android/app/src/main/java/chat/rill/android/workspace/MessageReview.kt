package chat.rill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.rill.android.R
import chat.rill.android.ui.*
import chat.rill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Also used before a workspace exists. Never resolve a person, fetch a file, or start a playground. */
@Composable
internal fun LocalReading(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalReadOnly provides true, LocalPlaygrounds provides null, LocalReviewRenderer provides null,
        LocalGuestLabels provides null, LocalGuestDirectory provides null,
        LocalClock provides rememberClock(remember { PreferenceState() }),
        LocalThumbnails provides remember { ThumbnailCache() }, LocalEmoji provides remember { EmojiCatalog() }, content = content)
}

@Composable
internal fun MessageReview(message: Message) {
    when {
        message.sender.id in LocalMutedUsers.current -> Text(stringResource(R.string.muted_message))
        message.collapsed -> Text(stringResource(R.string.collapsed_message))
        else -> CompositionLocalProvider(LocalEditPreview provides true) {
            val widget = message.widget
            if (widget != null) WidgetCard(widget)
            else SelectionContainer { MessageText(message.body, LocalConversationLinks.current.origin.removePrefix("https://")) }
        }
    }
}

/** Preview the exact stored draft without submitting it to the server's Markdown endpoint. */
@Composable
internal fun MarkdownReview(text: String, rendered: String? = null, lines: Int? = null, widgets: Boolean = true,
                            images: Boolean = true, sourceToggle: Boolean = false, destination: Conversation? = null,
                            sourceAction: @Composable ((Boolean, () -> Unit) -> Unit)? = null) {
    if (text.isBlank() && rendered.isNullOrBlank()) return
    val local = LocalReadOnly.current
    val organization = if (local) "" else LocalConversationLinks.current.origin.removePrefix("https://")
    val snapshot = LocalReviewRenderer.current
    val pictures = !local && images && lines == null && LocalReviewImages.current
    var source by remember(text) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        if (source) SelectionContainer { Text(text, style = messageType.bodyMedium, fontFamily = mono) }
        else key(text, rendered, widgets, pictures, snapshot, destination) {
            val preview by produceState<Pair<MessageBody, MessageWidget?>?>(null) {
                val render = if (rendered.isNullOrBlank()) snapshot?.invoke(destination) else null
                value = withContext(Dispatchers.Default) {
                    val widget = if (widgets) widgetCommand(text) else null
                    val html = rendered?.takeIf(String::isNotBlank) ?: render?.invoke(text, pictures)
                        ?: localMarkdown(text, imagePreviews = false)
                    MessageBody(html, hidePreviews = !pictures, hideImages = !pictures) to widget
                }
            }
            val ready = preview
            if (ready == null) Spacer(Modifier.height(24.dp))
            else {
                val (body, widget) = ready
                when {
                    lines != null -> SummaryText(widget?.summaryRuns() ?: remember(body) {
                        body.blocks.summaryRuns(showStructure = rendered.isNullOrBlank())
                    }, lines)
                    widget != null -> WidgetCard(widget)
                    body.blocks.isEmpty() -> Text(text, style = messageType.bodyMedium)
                    else -> CompositionLocalProvider(LocalEditPreview provides true) {
                        SelectionContainer { MessageText(body, organization) }
                    }
                }
            }
        }
        if (sourceAction != null) sourceAction(source) { source = !source }
        else if (sourceToggle) TextButton({ source = !source }) {
            Text(stringResource(if (source) R.string.hide_source else R.string.source))
        }
    }
}

internal val LocalReviewImages = compositionLocalOf { false }
internal val LocalReviewRenderer = compositionLocalOf<((Conversation?) -> (String, Boolean) -> String)?> { null }

@Composable
internal fun DraftPreview(text: String, widgets: Boolean = true, images: Boolean = true, destination: Conversation? = null) {
    var preview by remember { mutableStateOf(false) }
    if (text.isBlank()) return
    TextButton({ preview = !preview }) { Text(stringResource(if (preview) R.string.hide_preview else R.string.preview_message)) }
    if (preview) MarkdownReview(text, widgets = widgets, images = images, destination = destination)
}
