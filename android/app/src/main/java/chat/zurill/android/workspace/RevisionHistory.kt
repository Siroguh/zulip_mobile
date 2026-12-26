package chat.zurill.android.workspace

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import chat.zurill.android.R
import chat.zurill.android.ui.*
import chat.zurill.core.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Composable
internal fun RevisionHistory(versions: List<Revision>, message: Message?, state: Workspace, me: Person,
                             people: Map<Long, Person>, close: () -> Unit) {
    val movesOnly = state.messageRules.history == HistoryAccess.Moves
    val thread = message?.conversation as? Conversation.Thread
    val images = message != null && state.canPreviewReview(message)
    val destinations = remember(versions, message?.conversation) {
        // Walk moves backwards from the current channel. Check both the current
        // message and each historical topic before showing any files.
        var channel = thread?.channel?.id
        versions.asReversed().map { version ->
            val id = version.channel ?: channel
            val chat = if (thread != null && id != null) Conversation.Thread(Channel(id, ""), version.topic) else message?.conversation
            channel = version.previousChannel ?: id
            chat
        }.asReversed()
    }
    val empty = LocalEmptyTopic.current
    fun channel(id: Long) = "#" + (state.subscriptions[id]?.channel?.name ?: thread?.channel?.takeIf { it.id == id }?.name ?: id)
    fun location(id: Long?, topic: String) = listOfNotNull(id?.let(::channel), topic.ifEmpty { empty }).joinToString(" › ")
    AlertDialog(onDismissRequest = close, containerColor = palette.surface,
        title = { Text(stringResource(if (movesOnly) R.string.move_history else R.string.history), style = type.titleLarge) },
        text = { LazyColumn(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (versions.size <= 1) item {
                Text(stringResource(if (movesOnly) R.string.no_moves else R.string.no_edits), style = type.bodyMedium)
            }
            items(versions.size) { position ->
                val index = versions.lastIndex - position
                val version = versions[index]
                val previous = versions.getOrNull(index - 1)
                val moved = previous != null && (previous.topic != version.topic || version.channel != null || version.previousChannel != null)
                val source = version.source.takeUnless { movesOnly }
                val before = previous?.source.takeUnless { movesOnly }
                val edited = previous != null && source != null && source != before
                val kind = when {
                    previous == null -> R.string.revision_original
                    edited && moved -> R.string.revision_both
                    moved -> R.string.moved
                    else -> R.string.edited
                }
                val actor = version.author ?: message?.sender?.id?.takeIf { !moved }
                val name = when (actor) {
                    null -> stringResource(R.string.revision_unknown)
                    in state.mutedUsers -> stringResource(R.string.muted_user)
                    me.id -> stringResource(R.string.you)
                    else -> (people[actor] ?: message?.sender?.takeIf { it.id == actor })?.displayName() ?: "#$actor"
                }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (position != 0) HorizontalDivider(color = palette.outlineVariant)
                    Text("${stringResource(kind)} · $name", Modifier.semantics { heading() }, style = type.titleSmall)
                    Text(LocalClock.current.exact(version.timestamp).replace('\n', ' '), style = type.labelSmall, color = palette.onSurfaceVariant)
                    if (moved && previous != null) {
                        Text(stringResource(R.string.revision_from, location(version.previousChannel, previous.topic)), style = type.bodySmall)
                        Text(stringResource(R.string.revision_to, location(version.channel, version.topic)), style = type.bodySmall)
                    } else if (thread != null && previous == null) {
                        Text(location(versions.firstNotNullOfOrNull { it.previousChannel }, version.topic), style = type.bodySmall)
                    }
                    if (source != null && (previous == null || edited)) {
                        val showImages = images && actor != null && actor !in state.mutedUsers
                        if (before == null) MarkdownReview(source, sourceToggle = true, images = showImages, destination = destinations[index])
                        else CompareRevision(before, source, showImages, destinations[index])
                    }
                }
            }
        } }, confirmButton = { TextButton(close) { Text(stringResource(R.string.close)) } })
}

@Composable
private fun CompareRevision(before: String, after: String, images: Boolean, destination: Conversation?) {
    var compare by remember(before, after) { mutableStateOf(false) }
    if (compare) {
        val changes by produceState<RevisionChanges?>(null, before, after) {
            value = withContext(Dispatchers.Default) { revisionChanges(before, after) }
        }
        RevisionText(before, changes?.removed.orEmpty(), removed = true)
        RevisionText(after, changes?.added.orEmpty(), removed = false)
    } else MarkdownReview(after, images = images, destination = destination)
    TextButton({ compare = !compare }) {
        Text(stringResource(if (compare) R.string.hide_revision_changes else R.string.show_revision_changes))
    }
}

@Composable
private fun RevisionText(text: String, ranges: List<IntRange>, removed: Boolean) {
    Text(stringResource(if (removed) R.string.revision_before else R.string.revision_after), style = type.labelMedium)
    val style = if (removed) SpanStyle(background = palette.error.copy(alpha = .18f), textDecoration = TextDecoration.LineThrough)
        else SpanStyle(background = palette.secondary.copy(alpha = .22f), textDecoration = TextDecoration.Underline)
    val marked = remember(text, ranges, style) { buildAnnotatedString {
        append(text)
        ranges.forEach { addStyle(style, it.first, it.last + 1) }
    } }
    SelectionContainer { Text(marked, style = messageType.bodyMedium) }
}
