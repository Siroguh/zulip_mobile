package chat.zurill.android.workspace

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*

@Composable
internal fun PreviewDialog(close: () -> Unit, content: @Composable () -> Unit) {
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(R.string.preview_message), style = type.titleLarge) },
        text = { Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp)) { content() } },
        confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}

/** Keep the review attached to the current row. A replacement or removal closes it. */
@Composable
internal fun PreviewAction(item: Any, summary: (@Composable () -> Unit)? = null, content: @Composable () -> Unit) {
    var open by remember(item) { mutableStateOf(false) }
    val label = stringResource(R.string.preview_message)
    if (summary == null) Tool(R.drawable.ms_visibility, label) { open = true }
    else Row(Modifier.fillMaxWidth().clickable(onClickLabel = label) { open = true }.heightIn(min = 48.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(Modifier.weight(1f)) { summary() }
        Symbol(R.drawable.ms_visibility, color = palette.onSurfaceVariant)
    }
    if (open) PreviewDialog({ open = false }, content)
}

@Composable
internal fun ReviewListedMessage(message: Message, images: Boolean) {
    Text(destinationLabel(message.conversation), style = type.labelMedium)
    Text("${message.sender.displayName()} · ${timeLabel(message.timestamp, true)}", style = type.titleSmall)
    // This row is supplied by the current list, which can differ from the open transcript.
    MessageReview(message, currentRowImages = images)
}

@Composable
internal fun MarkdownSummary(text: String, rendered: String? = null, widgets: Boolean = true, images: Boolean = true,
                            destination: Conversation? = null) {
    if (text.isBlank() && rendered.isNullOrBlank()) return
    key(rendered, destination, widgets) {
        PreviewAction(text, summary = {
            MarkdownReview(text, rendered, lines = 4, widgets = widgets, destination = destination)
        }) {
            MarkdownReview(text, rendered, widgets = widgets, images = images, sourceToggle = text.isNotBlank(), destination = destination)
        }
    }
}
