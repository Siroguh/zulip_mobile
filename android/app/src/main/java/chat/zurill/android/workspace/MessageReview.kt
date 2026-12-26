package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Also used before a workspace exists. Never resolve a person, fetch a file, or start a playground. */
@Composable
internal fun LocalReading(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalReadOnly provides true, LocalPlaygrounds provides null, LocalReviewRenderer provides null,
        LocalGuestLabels provides null, LocalGuestDirectory provides null, LocalReviewImages provides false, LocalReviewWorkspace provides null,
        LocalClock provides rememberClock(remember { PreferenceState() }),
        LocalThumbnails provides remember { ThumbnailCache() }, LocalEmoji provides remember { EmojiCatalog() }, content = content)
}

@Composable
internal fun MessageReview(message: Message, currentRowImages: Boolean? = null) {
    when {
        message.sender.id in LocalMutedUsers.current -> Text(stringResource(R.string.muted_message))
        message.collapsed -> Text(stringResource(R.string.collapsed_message))
        else -> CompositionLocalProvider(LocalEditPreview provides true) {
            val widget = message.widget
            if (widget != null) WidgetCard(widget)
            else SelectionContainer {
                ReviewBody(message.body, LocalConversationLinks.current.origin.removePrefix("https://"),
                    currentRowImages ?: (LocalReviewWorkspace.current?.canPreviewReview(message) == true))
            }
        }
    }
}

/** Use the live image viewer only on the upload-only projection. Keep website cards
 * readable without ever opting reviews into proxy images, videos or GIF providers. */
@Composable
internal fun ReviewBody(body: MessageBody, organization: String, images: Boolean) {
    val uploads = if (images && !LocalReadOnly.current && LocalReviewImages.current) remember(body, organization) {
        body.uploadReviewBlocks(organization)
    } else null
    val blocks = uploads ?: body.blocks
    CompositionLocalProvider(LocalLinkedMedia provides false, LocalUploadReview provides (uploads != null)) {
        key(blocks) { BodyBlocks(blocks, organization) }
    }
}

/** Preview the exact stored draft without submitting it to the server's Markdown endpoint. */
@Composable
internal fun MarkdownReview(text: String, rendered: String? = null, lines: Int? = null, widgets: Boolean = true,
                            images: Boolean = true, sourceToggle: Boolean = false, destination: Conversation? = null) {
    if (text.isBlank() && rendered.isNullOrBlank()) return
    val local = LocalReadOnly.current
    val organization = if (local) "" else LocalConversationLinks.current.origin.removePrefix("https://")
    val snapshot = LocalReviewRenderer.current
    val pictures = !local && images && lines == null && LocalReviewImages.current &&
        LocalReviewWorkspace.current?.canPreviewUploads(destination) == true
    var source by remember(text) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth()) {
        if (source) SelectionContainer { Text(text, style = messageType.bodyMedium, fontFamily = mono) }
        else key(text, rendered, widgets, pictures, snapshot, destination) {
            val preview by produceState<Pair<MessageBody, MessageWidget?>?>(null) {
                val render = if (rendered.isNullOrBlank()) snapshot?.invoke(destination) else null
                value = withContext(Dispatchers.Default) {
                    val widget = if (widgets) widgetCommand(text) else null
                    // Keep server thumbnails, but don't guess a thumbnail format for local Markdown.
                    val html = rendered?.takeIf(String::isNotBlank) ?: render?.invoke(text, false)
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
                        SelectionContainer { ReviewBody(body, organization, pictures) }
                    }
                }
            }
        }
        if (sourceToggle) TextButton({ source = !source }) {
            Text(stringResource(if (source) R.string.hide_source else R.string.source))
        }
    }
}

internal val LocalReviewImages = compositionLocalOf { false }
internal val LocalReviewWorkspace = compositionLocalOf<Workspace?> { null }
internal val LocalReviewRenderer = compositionLocalOf<((Conversation?) -> (String, Boolean) -> String)?> { null }

@Composable
internal fun DraftPreview(text: String, widgets: Boolean = true, images: Boolean = true, destination: Conversation? = null) {
    var preview by remember { mutableStateOf(false) }
    if (text.isBlank()) return
    TextButton({ preview = !preview }) { Text(stringResource(if (preview) R.string.hide_preview else R.string.preview_message)) }
    if (preview) MarkdownReview(text, widgets = widgets, images = images, destination = destination)
}
